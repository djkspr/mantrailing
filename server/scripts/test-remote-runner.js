'use strict';

// Côté machine de test, lancé par le job Jenkins « tests-mantrailing-api » (server/jenkins/tests.xml) une fois le
// code reçu : dépendances npm réinstallées si package-lock.json a changé depuis le passage précédent, puis test:all
// (qui démarre lui-même la base MariaDB locale, conteneur mantrailing-mariadb sur le port 3307).
//
// Usage : node scripts/test-remote-runner.js   (dans server/)
const { spawnSync } = require('node:child_process');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const serverDir = path.join(__dirname, '..');
const run = (cmd, args) => spawnSync(cmd, args, { cwd: serverDir, stdio: 'inherit', shell: true }).status === 0;
const sleep = (ms) => Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);

const hash = crypto.createHash('sha256').update(fs.readFileSync(path.join(serverDir, 'package-lock.json'))).digest('hex');
const marker = path.join(serverDir, 'node_modules', '.test-remote-lock-hash');
if (!fs.existsSync(marker) || fs.readFileSync(marker, 'utf8') !== hash) {
  console.log('\x1b[36mpackage-lock.json modifié : npm ci…\x1b[0m');
  // Dossier verrouillé un instant (antivirus : ENOTEMPTY) : une seconde tentative.
  let ok = run('npm', ['ci', '--no-audit', '--no-fund']);
  if (!ok) {
    sleep(10_000);
    ok = run('npm', ['ci', '--no-audit', '--no-fund']);
  }
  if (!ok) process.exit(1);
  fs.writeFileSync(marker, hash);
}

// Sortie lue par Jenkins, sans terminal : couleurs forcées.
process.env.FORCE_COLOR ??= '1';
process.exit(spawnSync('node', [path.join(__dirname, 'test-all.js')], { cwd: serverDir, stdio: 'inherit' }).status ?? 1);
