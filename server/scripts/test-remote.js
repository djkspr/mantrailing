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
//                                    de test (job tests-mantrailing-android, tools/jenkins/tests-android.xml), étiquette « android-tested »
// (Même outil que dans les autres projets, recopié : les projets restent indépendants.)
const { spawnSync, execSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

const serverDir = path.join(__dirname, '..');
const root = path.join(serverDir, '..');
const git = (args, env) => execSync(`git ${args}`, { cwd: root, encoding: 'utf8', env: { ...process.env, ...env } }).trim();
const { jenkinsConfig, runJenkinsJob, fail, red, yellow } = require('./jenkins-client');

const target = process.argv[2] ?? 'api';
if (!['api', 'android'].includes(target)) fail(`Cible inconnue : ${target} (api ou android).`);
const android = target === 'android';
const JOB = android ? 'tests-mantrailing-android' : 'tests-mantrailing-api';
const JOB_XML = android ? path.join(root, 'tools', 'jenkins', 'tests-android.xml') : path.join(serverDir, 'jenkins', 'tests.xml');
// Étiquette des versions testées : « api-tested » (version que server/deploy.ps1 déploie), « android-tested »
// (version que release.ps1 -Tested publie, par npm run deploy:remote -- android).
const TAG = android ? 'android-tested' : 'api-tested';
const host = process.env.TEST_REMOTE;
const dir = process.env.TEST_REMOTE_DIR || 'C:/Users/djksp/test-runner/mantrailing';
if (!host) fail("TEST_REMOTE n'est pas défini (ex. djksp@192.168.1.149).");
const jenkins = jenkinsConfig(host);

// Instantané du dossier de travail : HEAD s'il est propre, sinon un commit temporaire construit dans une copie de
// l'index (ni l'index ni les fichiers ne bougent).
const head = git('rev-parse HEAD');
const dirty = git('status --porcelain');
// Comme test:all : seules comptent les modifications des fichiers suivis de server/.
// Appli : tout le dépôt (le versionCode compte les commits, l'AAB embarque tout).
const serverStatus = () => git(`status --porcelain --untracked-files=no${android ? '' : ' -- server'}`);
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
const label = `${git('log -1 --format="%h — %s"')}${dirtyTracked ? ` + modifications non commitées${android ? '' : ' (server/)'}` : dirty ? ' + autres modifications' : ''}`;
console.log(`Commit testé : ${label}`);

// Envoi de l'instantané, une référence par passage (plusieurs peuvent attendre leur tour dans Jenkins ; le job la
// supprime une fois le code en place).
if (spawnSync('git', ['push', '--quiet', `${host}:${dir}`, `+${snapshot}:refs/test-runs/${snapshot}`], { cwd: root, stdio: 'inherit' }).status !== 0) {
  fail('Envoi du code à la machine de test impossible (machine éteinte, hors du réseau, clé SSH ?).');
}

runJenkinsJob({
  jenkins,
  job: JOB,
  xmlPath: JOB_XML,
  params: { SNAPSHOT: snapshot, LABEL: label },
  what: 'les tests',
})
  .then(({ result, buildUrl }) => {
    if (result !== 'SUCCESS') {
      console.log(red(`Tests en échec sur la machine de test (Jenkins : ${result}) : version non marquée. ${buildUrl ? `Journal : ${buildUrl}console` : ''}`));
      process.exit(1);
    }
    if (dirtyTracked || serverStatus()) {
      console.log(yellow(`Tests passés, mais modifications non commitées : version non marquée « ${TAG} ».`));
    } else if (git('rev-parse HEAD') !== head) {
      console.log(yellow('Tests passés, mais le commit a changé pendant les tests : version non marquée.'));
    } else {
      git(`tag -f ${TAG} ${head}`);
      console.log(`\x1b[32mÉtiquette « ${TAG} » posée ici sur ${git('log -1 --format="%h — %s"')}\x1b[0m`);
    }
  })
  .catch((e) => fail(`Erreur pendant le suivi de Jenkins : ${e.message}`));
