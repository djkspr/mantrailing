'use strict';

// Mise à jour du serveur pendant le déploiement (server/deploy.ps1) : l'hébergement n'offre que le FTP, sans commande
// à distance — c'est donc l'API elle-même qui installe ses dépendances npm quand package-lock.json a changé.
// Protégé par un secret (DEPLOY_SECRET côté serveur, MANTRAILING_DEPLOY_SECRET sur le poste qui déploie), envoyé dans
// l'en-tête x-deploy-secret. Sans secret configuré, ces routes n'existent pas (404).
//
// POST /deploy/npm-install { force? } : installe les dépendances (cloudlinux-selector sur o2switch, sinon npm) si
//   package-lock.json diffère de la dernière
//   installation réussie (ou force) ; répond tout de suite.
// GET  /deploy/npm-install : état de l'installation (fichier tmp/npm-install.json).
// POST /deploy/run-migrations : migrations (structure, migrations/) puis seeds (données, seeds/) avec knex, comme
//   pour l'API de la brasserie ; lancé par deploy.ps1 une fois l'API redémarrée sur la nouvelle version.
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { spawn } = require('node:child_process');
const express = require('express');

const TIMEOUT_MS = 10 * 60_000;
// Démarrage de ce processus : une installation « en cours » lancée avant lui a été coupée par un redémarrage.
const PROCESS_STARTED_AT = Date.now() - process.uptime() * 1000;

function secretMatches(given, expected) {
  if (typeof given !== 'string' || !expected) return false;
  const a = crypto.createHash('sha256').update(given).digest();
  const b = crypto.createHash('sha256').update(expected).digest();
  return crypto.timingSafeEqual(a, b);
}

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch {
    return null;
  }
}

/** Outil de CloudLinux (o2switch) qui gère l'environnement Node des applis, s'il est installé. */
function findCloudLinuxSelector() {
  return ['/usr/bin/cloudlinux-selector', '/usr/sbin/cloudlinux-selector'].find((p) => fs.existsSync(p)) ?? null;
}

/**
 * Commande d'installation des dépendances.
 * - CloudLinux (o2switch) : `cloudlinux-selector install-modules` (le « Run NPM Install » du panneau). Un `npm install`
 *   ordinaire remplacerait le lien node_modules de l'environnement par un vrai dossier, refusé ensuite par le panneau.
 * - Ailleurs : npm de l'environnement Node de l'appli (même dossier que node), sinon celui du PATH.
 */
function installCommand({ appRoot, selector = findCloudLinuxSelector(), home = require('node:os').homedir() }) {
  if (selector) {
    const appRootFromHome = path.relative(home, appRoot).split(path.sep).join('/');
    return { cmd: selector, args: ['install-modules', '--json', '--interpreter', 'nodejs', '--app-root', appRootFromHome] };
  }
  const local = path.join(path.dirname(process.execPath), process.platform === 'win32' ? 'npm.cmd' : 'npm');
  return { cmd: fs.existsSync(local) ? local : 'npm', args: ['install', '--omit=dev', '--no-audit', '--no-fund'] };
}

/**
 * @param {object} options
 * @param {string} options.appRoot dossier de l'application (package-lock.json, tmp/)
 * @param {string|undefined} options.secret secret attendu ; absent : routes désactivées
 * @param {() => {cmd: string, args: string[]}} [options.npmCommand] commande lancée (tests)
 * @param {() => Promise<object>} [options.runMigrations] migrations puis seeds (migrate.js)
 * @param {boolean} [options.modulesLinkRequired] node_modules doit être le lien de l'environnement Node de CloudLinux
 *   (o2switch), créé une première fois par « Run NPM Install ». Par défaut : CloudLinux présent.
 */
function createDeployRouter({
  appRoot,
  secret,
  npmCommand = () => installCommand({ appRoot }),
  runMigrations,
  modulesLinkRequired = findCloudLinuxSelector() !== null,
}) {
  const router = express.Router();
  const tmp = path.join(appRoot, 'tmp');
  const statusFile = path.join(tmp, 'npm-install.json');
  const installedHash = path.join(tmp, 'installed-lock.sha256');

  const writeStatus = (status) => {
    fs.mkdirSync(tmp, { recursive: true });
    fs.writeFileSync(statusFile, JSON.stringify(status, null, 2));
  };
  const lockHash = () =>
    crypto.createHash('sha256').update(fs.readFileSync(path.join(appRoot, 'package-lock.json'))).digest('hex');

  router.use((req, res, next) => {
    if (!secret) return res.status(404).json({ error: 'Introuvable.' });
    if (!secretMatches(req.get('x-deploy-secret'), secret)) return res.status(403).json({ error: 'Accès refusé.' });
    next();
  });

  // « Run NPM Install » de CloudLinux (cloudlinux-selector) redémarre l'appli : le processus qui attendait la fin de
  // l'installation disparaît et l'état resterait « running » (deploy.ps1 abandonnait alors au bout de 10 minutes).
  // Le nouveau processus conclut d'après ce qui est installé : chaque dépendance de package.json présente, dans la
  // version de package-lock.json = réussi.
  const settleInterrupted = () => {
    const current = readJson(statusFile);
    if (current?.state !== 'running' || current.pid === process.pid) return current;
    if (new Date(current.startedAt).getTime() >= PROCESS_STARTED_AT) return current;
    const deps = Object.keys(readJson(path.join(appRoot, 'package.json'))?.dependencies ?? {});
    const locked = readJson(path.join(appRoot, 'package-lock.json'))?.packages ?? {};
    const wrong = deps.filter((name) => {
      const installed = readJson(path.join(appRoot, 'node_modules', name, 'package.json'));
      const expected = locked[`node_modules/${name}`]?.version;
      return !installed || (expected && installed.version !== expected);
    });
    const ok = wrong.length === 0 && current.lockHash === lockHash();
    if (ok) fs.writeFileSync(installedHash, current.lockHash);
    const settled = {
      ...current,
      state: ok ? 'done' : 'failed',
      finishedAt: new Date(PROCESS_STARTED_AT).toISOString(),
      exitCode: ok ? 0 : null,
      error: ok ? null : `installation coupée par un redémarrage de l'appli${wrong.length ? ` ; absent ou pas à la bonne version : ${wrong.join(', ')}` : ''}`,
      output: ok ? 'Installation coupée par le redémarrage de l’appli ; toutes les dépendances sont à la bonne version.' : '',
    };
    writeStatus(settled);
    console.log(`Déploiement : npm install coupé par un redémarrage, ${ok ? 'dépendances à jour' : `à refaire (${wrong.join(', ')})`}`);
    return settled;
  };

  router.post('/npm-install', (req, res) => {
    const current = settleInterrupted();
    if (current?.state === 'running' && Date.now() - new Date(current.startedAt).getTime() < TIMEOUT_MS) {
      return res.status(202).json({ status: 'running', startedAt: current.startedAt });
    }
    // CloudLinux : les modules vivent dans l'environnement de l'appli, derrière le lien node_modules créé par
    // « Run NPM Install ». Sans ce lien, npm créerait un vrai dossier dans l'appli, refusé ensuite par le panneau.
    if (modulesLinkRequired) {
      const link = fs.lstatSync(path.join(appRoot, 'node_modules'), { throwIfNoEntry: false });
      if (!link?.isSymbolicLink()) {
        return res.status(409).json({
          error: "node_modules n'est pas le lien de l'environnement Node : clique « Run NPM Install » dans cPanel.",
          needsPanelInstall: true,
        });
      }
    }
    const hash = lockHash();
    const installed = fs.existsSync(installedHash) ? fs.readFileSync(installedHash, 'utf8').trim() : null;
    if (!req.body?.force && installed === hash) return res.json({ status: 'up-to-date' });

    const { cmd, args } = npmCommand();
    const startedAt = new Date().toISOString();
    writeStatus({ state: 'running', startedAt, pid: process.pid, lockHash: hash, command: [path.basename(cmd), ...args].join(' ') });
    // Shell seulement pour npm sous Windows (npm.cmd) : il casserait les guillemets d'une commande node -e (tests).
    const child = spawn(cmd, args, {
      cwd: appRoot,
      env: process.env,
      shell: process.platform === 'win32' && cmd !== process.execPath,
    });
    let output = '';
    const keep = (d) => {
      output = (output + d.toString()).slice(-4000); // fin du journal seulement
    };
    child.stdout.on('data', keep);
    child.stderr.on('data', keep);
    const timer = setTimeout(() => child.kill(), TIMEOUT_MS);
    let finished = false;
    const finish = (code, error) => {
      if (finished) return;
      finished = true;
      clearTimeout(timer);
      const ok = code === 0;
      if (ok) fs.writeFileSync(installedHash, hash);
      writeStatus({
        state: ok ? 'done' : 'failed',
        startedAt,
        finishedAt: new Date().toISOString(),
        exitCode: code,
        error: error ?? null,
        output,
        lockHash: hash,
      });
      console.log(`Déploiement : npm install ${ok ? 'terminé' : `échoué (code ${code})`}`);
    };
    child.on('error', (err) => finish(-1, err.message));
    child.on('close', (code) => finish(code));
    res.status(202).json({ status: 'started', startedAt });
  });

  router.get('/npm-install', (_req, res) => {
    res.json(settleInterrupted() ?? { state: 'none' });
  });

  router.post('/run-migrations', async (_req, res) => {
    if (!runMigrations) return res.status(404).json({ error: 'Introuvable.' });
    try {
      const result = await runMigrations();
      console.log(`Déploiement : migrations ${result.migrations.files.join(', ') || 'aucune'}`);
      res.json({
        success: true,
        migrations: result.migrations,
        seeds: result.seeds.map((file) => path.basename(file)),
      });
    } catch (err) {
      console.error('Déploiement : échec des migrations', err);
      res.status(500).json({ error: err.message || String(err) });
    }
  });

  return router;
}

module.exports = { createDeployRouter, secretMatches, installCommand };
