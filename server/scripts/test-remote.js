// Lance les tests de l'API (`npm run test:all`) sur la machine de test, par Jenkins : l'état exact du dossier de
// travail (modifications non commitées et nouveaux fichiers compris) y est envoyé par git (SSH), puis le job Jenkins
// « tests-mantrailing-api » fait le passage (server/scripts/test-remote-runner.js là-bas). Sa sortie s'affiche ici
// au fil de l'eau ; Jenkins garde le journal de chaque passage et le montre en direct (lien affiché au lancement).
//
// Comme `npm run test:all`, l'étiquette « api-tested » (celle que server/deploy.ps1 déploie) est posée ICI si tout
// passe, que server/ n'avait aucune modification non commitée et que le commit n'a pas changé pendant les tests.
//
// Le job est mis à jour depuis server/jenkins/tests.xml à chaque lancement : c'est ce fichier qu'on modifie, pas la
// configuration dans Jenkins (elle serait écrasée).
//
// Variables d'environnement de ce poste :
//   TEST_REMOTE      compte et machine SSH de test, ex. djksp@192.168.1.149
//   TEST_REMOTE_DIR  copie du dépôt là-bas (défaut : C:/Users/djksp/test-runner/mantrailing)
//   JENKINS_USER, JENKINS_TOKEN  compte Jenkins et son jeton d'API (Jenkins → son nom → Security → API Token)
//   JENKINS_URL      défaut : http://<machine de TEST_REMOTE>:8090
// Installation : server/README.md, « Tests sur la machine de test ».
//
// Usage (dans server/ ; Ctrl+C arrête seulement le suivi : les tests continuent dans Jenkins) :
//   npm run test:remote              tests de l'API (job tests-mantrailing-api, server/jenkins/tests.xml)
//   npm run test:remote -- android   tests de l'appli Android, unitaires puis d'interface sur un émulateur de la machine
//                                    de test (job tests-mantrailing-android, tools/jenkins/tests-android.xml), sans étiquette
// (Même outil que dans les autres projets, recopié : les projets restent indépendants.)
const { spawnSync, execSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

const serverDir = path.join(__dirname, '..');
const root = path.join(serverDir, '..');
const git = (args, env) => execSync(`git ${args}`, { cwd: root, encoding: 'utf8', env: { ...process.env, ...env } }).trim();
const red = (s) => `\x1b[31m${s}\x1b[0m`;
const yellow = (s) => `\x1b[33m${s}\x1b[0m`;
const fail = (message, code = 2) => {
  console.error(red(message));
  process.exit(code);
};

const target = process.argv[2] ?? 'api';
if (!['api', 'android'].includes(target)) fail(`Cible inconnue : ${target} (api ou android).`);
const android = target === 'android';
const JOB = android ? 'tests-mantrailing-android' : 'tests-mantrailing-api';
const JOB_XML = android ? path.join(root, 'tools', 'jenkins', 'tests-android.xml') : path.join(serverDir, 'jenkins', 'tests.xml');
// Étiquette des versions testées : l'API seulement (server/deploy.ps1) ; l'appli est testée par release.ps1 avant envoi.
const TAG = android ? null : 'api-tested';
const host = process.env.TEST_REMOTE;
const dir = process.env.TEST_REMOTE_DIR || 'C:/Users/djksp/test-runner/mantrailing';
if (!host) fail("TEST_REMOTE n'est pas défini (ex. djksp@192.168.1.149).");
const jenkins = (process.env.JENKINS_URL || `http://${host.split('@').pop()}:8090`).replace(/\/+$/, '');
const { JENKINS_USER: user, JENKINS_TOKEN: token } = process.env;
if (!user || !token) fail("JENKINS_USER ou JENKINS_TOKEN non défini (compte Jenkins et jeton d'API : Jenkins → son nom → Security).");

// Instantané du dossier de travail : HEAD s'il est propre, sinon un commit temporaire construit dans une copie de
// l'index (ni l'index ni les fichiers ne bougent).
const head = git('rev-parse HEAD');
const dirty = git('status --porcelain');
// Comme test:all : seules comptent les modifications des fichiers suivis de server/.
const serverStatus = () => git('status --porcelain --untracked-files=no -- server');
const dirtyTracked = serverStatus();
let snapshot = head;
if (dirty) {
  const index = path.join(os.tmpdir(), `test-remote-index-${process.pid}`);
  const env = { GIT_INDEX_FILE: index };
  try {
    fs.copyFileSync(path.resolve(root, git('rev-parse --git-path index')), index);
    git('add -A', env);
    snapshot = git(`commit-tree ${git('write-tree', env)} -p HEAD -m "test:remote - modifications non commitees"`, env);
  } finally {
    fs.rmSync(index, { force: true });
  }
}
const label = `${git('log -1 --format="%h — %s"')}${android ? (dirty ? ' + modifications non commitées' : '') : dirtyTracked ? ' + modifications non commitées (server/)' : dirty ? ' + autres modifications' : ''}`;
console.log(`Commit testé : ${label}`);

// Envoi de l'instantané, une référence par passage (plusieurs peuvent attendre leur tour dans Jenkins ; le job la
// supprime une fois le code en place).
if (spawnSync('git', ['push', '--quiet', `${host}:${dir}`, `+${snapshot}:refs/test-runs/${snapshot}`], { cwd: root, stdio: 'inherit' }).status !== 0) {
  fail('Envoi du code à la machine de test impossible (machine éteinte, hors du réseau, clé SSH ?).');
}

// --- Jenkins (API REST, jeton d'API : pas de jeton CSRF à demander) ---
const auth = `Basic ${Buffer.from(`${user}:${token}`).toString('base64')}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function api(pathname, { method = 'GET', body, type } = {}) {
  const res = await fetch(jenkins + pathname, {
    method,
    body,
    headers: { Authorization: auth, ...(type && { 'Content-Type': type }) },
    redirect: 'manual',
    signal: AbortSignal.timeout(30_000),
  });
  if (res.status === 401 || res.status === 403) fail(`Jenkins refuse le compte ${user} (HTTP ${res.status}) : JENKINS_USER / JENKINS_TOKEN à vérifier.`);
  return res;
}
// Requête répétée tant que Jenkins est injoignable, au plus 30 minutes d'affilée : les tests continuent là-bas.
let lostSince = null;
let buildUrl = null;
async function patiently(fn) {
  for (;;) {
    try {
      const value = await fn();
      lostSince = null;
      return value;
    } catch (e) {
      lostSince ??= Date.now();
      if (Date.now() - lostSince > 30 * 60_000) fail(`Jenkins injoignable depuis 30 minutes : suivi abandonné. Passage : ${buildUrl ?? jenkins}`);
      console.log(yellow(`\nJenkins injoignable (${e.cause?.code ?? e.message}) ; les tests continuent là-bas. Nouvel essai dans 20 s…`));
      await sleep(20_000);
    }
  }
}
process.on('SIGINT', () => {
  console.log(yellow(`\nSuivi arrêté ; les tests continuent dans Jenkins${buildUrl ? ` : ${buildUrl}` : '.'}`));
  process.exit(130);
});

(async () => {
  // Job créé ou mis à jour depuis le dépôt.
  const xml = fs.readFileSync(JOB_XML);
  const type = 'application/xml; charset=utf-8';
  let res = await patiently(() => api(`/job/${JOB}/config.xml`, { method: 'POST', body: xml, type }));
  if (res.status === 404) res = await api(`/createItem?name=${JOB}`, { method: 'POST', body: xml, type });
  if (!res.ok) fail(`Mise à jour du job Jenkins ${JOB} impossible (HTTP ${res.status}) : ${(await res.text()).slice(0, 300)}`);

  res = await api(`/job/${JOB}/buildWithParameters`, { method: 'POST', body: new URLSearchParams({ SNAPSHOT: snapshot, LABEL: label }) });
  // L'adresse renvoyée peut porter l'URL configurée dans Jenkins (localhost) : seul son chemin sert.
  const queue = res.headers.get('location')?.match(/\/queue\/item\/\d+\//)?.[0];
  if (res.status !== 201 || !queue) fail(`Lancement du job Jenkins ${JOB} impossible (HTTP ${res.status}).`);

  let number = null;
  let why = null;
  while (number === null) {
    const item = await patiently(async () => (await api(`${queue}api/json`)).json());
    if (item.cancelled) fail('Passage annulé dans la file de Jenkins : version non marquée.', 1);
    number = item.executable?.number ?? null;
    if (number === null) {
      if (item.why && item.why !== why) console.log(yellow(`En attente dans Jenkins : ${item.why}`));
      why = item.why;
      await sleep(2000);
    }
  }
  buildUrl = `${jenkins}/job/${JOB}/${number}/`;
  console.log(`Passage Jenkins n° ${number}, à suivre aussi sur ${buildUrl}console\n`);

  // Journal au fil de l'eau, sans l'horodatage ni les annotations de Jenkins (ESC[8m ha:////… ESC[0m, invisibles dans son interface)
  // ni les lignes de structure du pipeline (« [Pipeline] … »).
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
      const r = await api(`/job/${JOB}/${number}/logText/progressiveText?start=${start}`);
      return { text: await r.text(), size: Number(r.headers.get('x-text-size')), more: r.headers.get('x-more-data') === 'true' };
    });
    if (size >= start) start = size;
    print(text, !more);
    if (!more) break;
    await sleep(1500);
  }

  let result = null;
  while (!result) {
    ({ result } = await patiently(async () => (await api(`/job/${JOB}/${number}/api/json?tree=result`)).json()));
    if (!result) await sleep(2000);
  }
  if (result !== 'SUCCESS') {
    console.log(red(`Tests en échec sur la machine de test (Jenkins : ${result}) : version non marquée. Journal : ${buildUrl}console`));
    process.exit(1);
  }
  if (!TAG) {
    console.log('\x1b[32mTests passés.\x1b[0m');
  } else if (dirtyTracked || serverStatus()) {
    console.log(yellow(`Tests passés, mais modifications non commitées : version non marquée « ${TAG} ».`));
  } else if (git('rev-parse HEAD') !== head) {
    console.log(yellow('Tests passés, mais le commit a changé pendant les tests : version non marquée.'));
  } else {
    git(`tag -f ${TAG} ${head}`);
    console.log(`\x1b[32mÉtiquette « ${TAG} » posée ici sur ${git('log -1 --format="%h — %s"')}\x1b[0m`);
  }
})().catch((e) => fail(`Erreur pendant le suivi de Jenkins : ${e.message}${buildUrl ? ` (passage : ${buildUrl})` : ''}`));
