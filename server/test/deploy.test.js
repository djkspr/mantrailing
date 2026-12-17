'use strict';

// Installation des dépendances pendant un déploiement : secret, « déjà à jour », installation réussie ou en échec.
// La commande npm est remplacée par une commande node simulée (aucune installation réelle).
const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const express = require('express');
const { createDeployRouter } = require('../src/deploy');

let root;
let exitCode = 0;
let server;
let base;

before(async () => {
  root = fs.mkdtempSync(path.join(os.tmpdir(), 'mantrailing-deploy-'));
  fs.writeFileSync(path.join(root, 'package-lock.json'), '{"lockfileVersion":3}');
  const app = express();
  app.use(express.json());
  app.use(
    '/deploy',
    createDeployRouter({
      appRoot: root,
      secret: 'le-secret',
      npmCommand: () => ({ cmd: process.execPath, args: ['-e', `console.log('npm simulé'); process.exit(${exitCode})`] }),
    })
  );
  await new Promise((resolve) => {
    server = app.listen(0, resolve);
  });
  base = `http://127.0.0.1:${server.address().port}/deploy/npm-install`;
});

after(() => {
  server.close();
  fs.rmSync(root, { recursive: true, force: true });
});

const call = async (method, secret, body) => {
  const res = await fetch(base, {
    method,
    headers: { 'content-type': 'application/json', ...(secret ? { 'x-deploy-secret': secret } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  return { status: res.status, body: await res.json() };
};

async function waitFinished() {
  for (let i = 0; i < 50; i++) {
    const { body } = await call('GET', 'le-secret');
    if (body.state !== 'running') return body;
    await new Promise((r) => setTimeout(r, 100));
  }
  throw new Error('installation jamais terminée');
}

test('sans le bon secret : refusé', async () => {
  assert.equal((await call('POST', null, {})).status, 403);
  assert.equal((await call('POST', 'mauvais', {})).status, 403);
  assert.equal((await call('GET', 'mauvais')).status, 403);
});

test('installation, puis « déjà à jour » tant que package-lock.json ne change pas', async () => {
  assert.deepEqual((await call('GET', 'le-secret')).body, { state: 'none' });
  const start = await call('POST', 'le-secret', {});
  assert.equal(start.status, 202);
  const done = await waitFinished();
  assert.equal(done.state, 'done');
  assert.match(done.output, /npm simulé/);

  assert.deepEqual((await call('POST', 'le-secret', {})).body, { status: 'up-to-date' });

  // Nouvelles dépendances : nouvelle installation.
  fs.writeFileSync(path.join(root, 'package-lock.json'), '{"lockfileVersion":3,"packages":{}}');
  assert.equal((await call('POST', 'le-secret', {})).body.status, 'started');
  assert.equal((await waitFinished()).state, 'done');
});

test('installation en échec : état « failed » avec le code de sortie, à refaire', async () => {
  exitCode = 1;
  assert.equal((await call('POST', 'le-secret', { force: true })).body.status, 'started');
  const failed = await waitFinished();
  assert.equal(failed.state, 'failed');
  assert.equal(failed.exitCode, 1);
  exitCode = 0;
});

test('o2switch (CloudLinux) : jamais de vrai dossier node_modules, « Run NPM Install » demandé', async () => {
  const appRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'mantrailing-cloudlinux-'));
  fs.writeFileSync(path.join(appRoot, 'package-lock.json'), '{}');
  let ran = false;
  const app = express();
  app.use(express.json());
  app.use(
    '/deploy',
    createDeployRouter({
      appRoot,
      secret: 's',
      modulesLinkRequired: true,
      npmCommand: () => {
        ran = true;
        return { cmd: process.execPath, args: ['-e', ''] };
      },
    })
  );
  const other = await new Promise((resolve) => {
    const s = app.listen(0, () => resolve(s));
  });
  const post = () =>
    fetch(`http://127.0.0.1:${other.address().port}/deploy/npm-install`, {
      method: 'POST',
      headers: { 'x-deploy-secret': 's', 'content-type': 'application/json' },
      body: '{}',
    });
  try {
    // Pas encore de lien (premier déploiement) : refus, rien n'est lancé.
    let res = await post();
    assert.equal(res.status, 409);
    assert.equal((await res.json()).needsPanelInstall, true);
    // Vrai dossier (ce que npm aurait créé) : refus aussi.
    fs.mkdirSync(path.join(appRoot, 'node_modules'));
    res = await post();
    assert.equal(res.status, 409);
    assert.equal(ran, false);
    // Lien vers l'environnement (ce que crée le panneau) : installation.
    fs.rmdirSync(path.join(appRoot, 'node_modules'));
    const venv = fs.mkdtempSync(path.join(os.tmpdir(), 'mantrailing-venv-'));
    fs.symlinkSync(venv, path.join(appRoot, 'node_modules'), 'junction');
    res = await post();
    assert.equal(res.status, 202);
  } finally {
    other.close();
  }
});

test('installation coupée par le redémarrage de l’appli (CloudLinux) : conclue d’après les modules installés', async () => {
  const appRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'mantrailing-restart-'));
  const lock = JSON.stringify({
    lockfileVersion: 3,
    packages: { 'node_modules/mysql2': { version: '3.27.0' }, 'node_modules/kysely': { version: '0.28.20' } },
  });
  fs.writeFileSync(path.join(appRoot, 'package-lock.json'), lock);
  fs.writeFileSync(path.join(appRoot, 'package.json'), JSON.stringify({ dependencies: { mysql2: '3.27.0', kysely: '0.28.20' } }));
  const installModule = (name, version) => {
    fs.mkdirSync(path.join(appRoot, 'node_modules', name), { recursive: true });
    fs.writeFileSync(path.join(appRoot, 'node_modules', name, 'package.json'), JSON.stringify({ version }));
  };
  const hash = require('node:crypto').createHash('sha256').update(lock).digest('hex');
  // État laissé par le processus d'avant le redémarrage (autre pid, installation lancée avant ce processus).
  const stuck = JSON.stringify({ state: 'running', startedAt: new Date(Date.now() - 3_600_000).toISOString(), pid: -1, lockHash: hash });
  fs.mkdirSync(path.join(appRoot, 'tmp'));
  const app = express();
  app.use(express.json());
  app.use('/deploy', createDeployRouter({ appRoot, secret: 's', modulesLinkRequired: false }));
  const other = await new Promise((resolve) => {
    const s = app.listen(0, () => resolve(s));
  });
  const url = `http://127.0.0.1:${other.address().port}/deploy/npm-install`;
  const get = async () => (await fetch(url, { headers: { 'x-deploy-secret': 's' } })).json();
  try {
    // Ancienne version restée en place (installation coupée avant la fin) : échec tout de suite, pas 10 min d'attente.
    installModule('mysql2', '3.16.3');
    installModule('kysely', '0.28.20');
    fs.writeFileSync(path.join(appRoot, 'tmp', 'npm-install.json'), stuck);
    let state = await get();
    assert.equal(state.state, 'failed');
    assert.match(state.error, /mysql2/);
    assert.doesNotMatch(state.error, /kysely/);

    // Tout à la bonne version : réussi, et le déploiement suivant trouve les dépendances à jour.
    installModule('mysql2', '3.27.0');
    fs.writeFileSync(path.join(appRoot, 'tmp', 'npm-install.json'), stuck);
    state = await get();
    assert.equal(state.state, 'done');
    const again = await fetch(url, { method: 'POST', headers: { 'x-deploy-secret': 's', 'content-type': 'application/json' }, body: '{}' });
    assert.equal((await again.json()).status, 'up-to-date');

    // Installation lancée par ce processus-ci : jamais conclue à sa place.
    const mine = { state: 'running', startedAt: new Date().toISOString(), pid: process.pid, lockHash: hash };
    fs.writeFileSync(path.join(appRoot, 'tmp', 'npm-install.json'), JSON.stringify(mine));
    assert.equal((await get()).state, 'running');
  } finally {
    other.close();
    fs.rmSync(appRoot, { recursive: true, force: true });
  }
});

test('o2switch : installation par cloudlinux-selector (jamais un npm ordinaire, qui casserait le lien)', () => {
  const { installCommand } = require('../src/deploy');
  const onO2switch = installCommand({
    appRoot: '/home/gepi9588/mantrailing/api',
    selector: '/usr/bin/cloudlinux-selector',
    home: '/home/gepi9588',
  });
  assert.equal(onO2switch.cmd, '/usr/bin/cloudlinux-selector');
  assert.deepEqual(onO2switch.args, ['install-modules', '--json', '--interpreter', 'nodejs', '--app-root', 'mantrailing/api']);

  const elsewhere = installCommand({ appRoot: root, selector: null });
  assert.match(path.basename(elsewhere.cmd), /^npm/);
  assert.deepEqual(elsewhere.args, ['install', '--omit=dev', '--no-audit', '--no-fund']);
});

test('sans secret configuré : routes absentes', async () => {
  const app = express();
  app.use('/deploy', createDeployRouter({ appRoot: root, secret: undefined }));
  const other = await new Promise((resolve) => {
    const s = app.listen(0, () => resolve(s));
  });
  const res = await fetch(`http://127.0.0.1:${other.address().port}/deploy/npm-install`, {
    headers: { 'x-deploy-secret': 'nimporte' },
  });
  other.close();
  assert.equal(res.status, 404);
});
