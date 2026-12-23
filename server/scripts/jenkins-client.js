// Client Jenkins de test:remote et deploy:remote (scripts/test-remote.js, scripts/deploy-remote.js) : met le job à
// jour depuis sa définition versionnée, le lance avec ses paramètres (ou retrouve un passage déjà lancé), attend son
// tour dans la file, affiche son journal au fil de l'eau et rend son résultat. API REST avec un jeton d'API : pas de
// jeton CSRF à demander.
//
// Variables d'environnement du poste : JENKINS_USER, JENKINS_TOKEN (Jenkins → son nom → Security → API Token),
// JENKINS_URL (défaut : http://<machine de TEST_REMOTE>:8090).
// (Même outil que dans les autres projets, recopié : les projets restent indépendants.)
const fs = require('fs');

const red = (s) => `\x1b[31m${s}\x1b[0m`;
const yellow = (s) => `\x1b[33m${s}\x1b[0m`;
const fail = (message, code = 2) => {
  console.error(red(message));
  process.exit(code);
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** Adresse et compte Jenkins, ou arrêt avec un message si la configuration du poste manque. */
function jenkinsConfig(host) {
  const { JENKINS_USER: user, JENKINS_TOKEN: token } = process.env;
  if (!user || !token) fail('JENKINS_USER ou JENKINS_TOKEN non défini : cf. server/README.md.');
  const url = (process.env.JENKINS_URL || `http://${host.split('@').pop()}:8090`).replace(/\/+$/, '');
  return { url, user, token };
}

/** Accès à l'API de Jenkins, avec reprise tant que Jenkins est injoignable (au plus 30 minutes d'affilée). */
function jenkinsApi(jenkins, what) {
  const auth = `Basic ${Buffer.from(`${jenkins.user}:${jenkins.token}`).toString('base64')}`;
  async function api(pathname, { method = 'GET', body, type } = {}) {
    const res = await fetch(jenkins.url + pathname, {
      method,
      body,
      headers: { Authorization: auth, ...(type && { 'Content-Type': type }) },
      redirect: 'manual',
      signal: AbortSignal.timeout(30_000),
    });
    if (res.status === 401 || res.status === 403) fail(`Jenkins refuse le compte ${jenkins.user} (HTTP ${res.status}) : JENKINS_USER / JENKINS_TOKEN à vérifier.`);
    return res;
  }
  const state = { buildUrl: null };
  // Requête répétée tant que Jenkins est injoignable (coupure réseau, machine qui redémarre), au plus 30 minutes
  // d'affilée : le passage, lui, continue là-bas.
  let lostSince = null;
  async function patiently(fn) {
    for (;;) {
      try {
        const value = await fn();
        lostSince = null;
        return value;
      } catch (e) {
        lostSince ??= Date.now();
        if (Date.now() - lostSince > 30 * 60_000) fail(`Jenkins injoignable depuis 30 minutes : suivi abandonné. Passage : ${state.buildUrl ?? jenkins.url}`);
        console.log(yellow(`\nJenkins injoignable (${e.cause?.code ?? e.message}) ; ${what} continue là-bas. Nouvel essai dans 20 s…`));
        await sleep(20_000);
      }
    }
  }
  process.on('SIGINT', () => {
    console.log(yellow(`\nSuivi arrêté ; ${what} continue dans Jenkins${state.buildUrl ? ` : ${state.buildUrl}` : '.'}`));
    process.exit(130);
  });

  return { api, patiently, state };
}

/** Job créé ou mis à jour depuis sa définition versionnée. */
async function installJob(client, job, xmlPath) {
  const { api, patiently } = client;
  const xml = fs.readFileSync(xmlPath);
  const type = 'application/xml; charset=utf-8';
  let res = await patiently(() => api(`/job/${job}/config.xml`, { method: 'POST', body: xml, type }));
  if (res.status === 404) res = await api(`/createItem?name=${job}`, { method: 'POST', body: xml, type });
  if (!res.ok) fail(`Mise à jour du job Jenkins ${job} impossible (HTTP ${res.status}) : définition ${xmlPath} à vérifier.`);
}

/** Lance le job avec ses paramètres et rend le numéro du passage une fois sorti de la file d'attente. */
async function startBuild(client, job, params) {
  const { api, patiently } = client;
  const res = await api(`/job/${job}/buildWithParameters`, { method: 'POST', body: new URLSearchParams(params) });
  // L'adresse renvoyée peut porter l'URL configurée dans Jenkins (localhost) : seul son chemin sert.
  const queue = res.headers.get('location')?.match(/\/queue\/item\/\d+\//)?.[0];
  if (res.status !== 201 || !queue) fail(`Lancement du job Jenkins ${job} impossible (HTTP ${res.status}).`);

  // File d'attente de Jenkins (autre passage en cours…) jusqu'au démarrage du passage.
  let number = null;
  let why = null;
  while (number === null) {
    const item = await patiently(async () => (await api(`${queue}api/json`)).json());
    if (item.cancelled) return null;
    number = item.executable?.number ?? null;
    if (number === null) {
      if (item.why && item.why !== why) console.log(yellow(`En attente dans Jenkins : ${item.why}`));
      why = item.why;
      await sleep(2000);
    }
  }
  return number;
}

/** Derniers passages du job : numéro, nom affiché, en cours ou non, résultat. */
async function listBuilds(client, job, count = 15) {
  const { api, patiently } = client;
  const data = await patiently(async () => (await api(`/job/${job}/api/json?tree=builds[number,displayName,building,result]{0,${count}},inQueue`)).json());
  return { builds: data.builds ?? [], inQueue: Boolean(data.inQueue) };
}

/** Suit le journal d'un passage jusqu'au bout et rend son résultat (SUCCESS, FAILURE, ABORTED…) et son adresse. */
async function followBuild(client, jenkins, job, number) {
  const { api, patiently, state } = client;
  const buildUrl = (state.buildUrl = `${jenkins.url}/job/${job}/${number}/`);
  console.log(`Passage Jenkins n° ${number}, à suivre aussi sur ${buildUrl}console\n`);

  // Journal au fil de l'eau, sans l'horodatage ni les annotations de Jenkins (ESC[8m ha:////… ESC[0m, invisibles
  // dans son interface) ni les lignes de structure du pipeline (« [Pipeline] … »).
  let start = 0;
  let pending = '';
  const print = (text, flush) => {
    const lines = (pending + text).split('\n');
    pending = flush ? '' : lines.pop();
    for (const raw of lines) {
      // Horodatage de Jenkins (UTC) gardé dans son journal, retiré ici.
      const line = raw.replace(/\x1b\[8mha:[^\x1b]*\x1b\[0m/g, '').replace(/^\[\d{4}-\d\d-\d\dT[\d:.]+Z\] /, '');
      if (!line.startsWith('[Pipeline]')) process.stdout.write(`${line}\n`);
    }
  };
  for (;;) {
    const { text, size, more } = await patiently(async () => {
      const r = await api(`/job/${job}/${number}/logText/progressiveText?start=${start}`);
      return { text: await r.text(), size: Number(r.headers.get('x-text-size')), more: r.headers.get('x-more-data') === 'true' };
    });
    if (size >= start) start = size;
    print(text, !more);
    if (!more) break;
    await sleep(1500);
  }

  let result = null;
  while (!result) {
    ({ result } = await patiently(async () => (await api(`/job/${job}/${number}/api/json?tree=result`)).json()));
    if (!result) await sleep(2000);
  }
  return { result, buildUrl };
}

/**
 * Met le job à jour, le lance et suit son journal jusqu'au bout. `what` nomme ce qui tourne (« les tests »,
 * « le déploiement ») dans les messages. Rend le résultat de Jenkins (SUCCESS, FAILURE, ABORTED…) et l'adresse du passage.
 */
async function runJenkinsJob({ jenkins, job, xmlPath, params, what }) {
  const client = jenkinsApi(jenkins, what);
  await installJob(client, job, xmlPath);
  const number = await startBuild(client, job, params);
  if (number === null) return { result: 'CANCELLED', buildUrl: null };
  return followBuild(client, jenkins, job, number);
}

module.exports = { jenkinsConfig, jenkinsApi, installJob, startBuild, listBuilds, followBuild, runJenkinsJob, fail, red, yellow, sleep };
