// Déploie par Jenkins, depuis la machine de test, une version déjà testée sur ce poste. AUCUN test n'est relancé.
//   npm run deploy:remote              API : la version marquée « api-tested » (npm run test:remote), par
//                                      server/deploy.ps1 (job deploiement-mantrailing-api, server/jenkins/deploiement.xml)
//   npm run deploy:remote -- android   appli : la version marquée « android-tested » (npm run test:remote -- android),
//                                      par release.ps1 -Tested : AAB signé, envoyé sur Google Play, API déployée
//                                      d'abord si elle a changé (elle doit alors être « api-tested » sur le même commit)
//                                      (job publication-mantrailing-android, tools/jenkins/publication-android.xml)
//   options : --no-server-update (API : envoi seul) ; --track=internal|alpha|beta|production (appli, défaut internal)
// Le commit et ses étiquettes sont envoyés par git (SSH) au dépôt de déploiement de la machine de test ; la sortie
// s'affiche ici au fil de l'eau ; Jenkins garde le journal de chaque déploiement. Ctrl+C arrête seulement le suivi.
//
// Variables du poste : TEST_REMOTE, JENKINS_USER, JENKINS_TOKEN (cf. test-remote.js) ; DEPLOY_REMOTE_DIR, dépôt de
// déploiement là-bas (défaut : C:/Users/djksp/ci/mantrailing). Installation : server/README.md.
const { execSync, spawnSync } = require('child_process');
const path = require('path');
const { jenkinsConfig, runJenkinsJob, fail, red } = require('./jenkins-client');

const serverDir = path.join(__dirname, '..');
const root = path.join(serverDir, '..');
const git = (args) => execSync(`git ${args}`, { cwd: root, encoding: 'utf8' }).trim();
const tagCommit = (tag) => spawnSync('git', ['rev-parse', '--verify', '--quiet', `refs/tags/${tag}^{commit}`], { cwd: root, encoding: 'utf8' }).stdout.trim();

const args = process.argv.slice(2);
const android = args[0] === 'android';
const rest = android || args[0] === 'api' ? args.slice(1) : args;
const noServerUpdate = rest.includes('--no-server-update');
const track = (rest.find((a) => a.startsWith('--track=')) ?? '--track=internal').slice('--track='.length);
const unknown = rest.find((a) => a !== '--no-server-update' && !a.startsWith('--track='));
if (unknown || !['internal', 'alpha', 'beta', 'production'].includes(track) || (android && noServerUpdate) || (!android && rest.some((a) => a.startsWith('--track=')))) {
  fail('Usage : npm run deploy:remote [-- api] [--no-server-update]   ou   npm run deploy:remote -- android [--track=internal|alpha|beta|production]');
}

const host = process.env.TEST_REMOTE;
if (!host) fail("TEST_REMOTE n'est pas défini (ex. djksp@192.168.1.149).");
const dir = process.env.DEPLOY_REMOTE_DIR || 'C:/Users/djksp/ci/mantrailing';
const jenkins = jenkinsConfig(host);

const tag = android ? 'android-tested' : 'api-tested';
const commit = tagCommit(tag);
if (!commit) fail(`Aucune version marquée « ${tag} » sur ce poste : lancer d'abord npm run test:remote${android ? ' -- android' : ''} (dans server/).`);
console.log(`Version déployée (« ${tag} ») : ${git(`log -1 --format="%h — %s (%cr)" ${commit}`)}`);
if (git('rev-parse HEAD') !== commit) console.log('\x1b[33m(le dossier de travail est sur un autre commit : c’est bien la version marquée qui part)\x1b[0m');

// Le commit et ses étiquettes ; pour l'appli aussi « api-tested » (API déployée avant l'appli si elle a changé) et les
// étiquettes play-v* (notes de version depuis le dernier envoi). Le job vérifie que l'étiquette désigne le commit demandé.
const refs = [`+${commit}:refs/tags/${tag}`];
if (android) {
  const apiTested = tagCommit('api-tested');
  if (apiTested) refs.push(`+${apiTested}:refs/tags/api-tested`);
  refs.push('+refs/tags/play-v*:refs/tags/play-v*');
}
if (spawnSync('git', ['push', '--quiet', `${host}:${dir}`, ...refs], { cwd: root, stdio: 'inherit' }).status !== 0) {
  fail('Envoi de la version à la machine de test impossible (machine éteinte, hors du réseau, clé SSH ?).');
}

const summary = git(`log -1 --format="%h — %s" ${commit}`);
runJenkinsJob({
  jenkins,
  ...(android
    ? {
        job: 'publication-mantrailing-android',
        xmlPath: path.join(root, 'tools', 'jenkins', 'publication-android.xml'),
        params: { COMMIT: commit, TRACK: track, LABEL: `${track} — ${summary}` },
      }
    : {
        job: 'deploiement-mantrailing-api',
        xmlPath: path.join(serverDir, 'jenkins', 'deploiement.xml'),
        params: { COMMIT: commit, OPTIONS: noServerUpdate ? '-NoServerUpdate' : '', LABEL: `api — ${summary}` },
      }),
  what: android ? 'la publication' : 'le déploiement',
})
  .then(({ result, buildUrl }) => {
    if (result !== 'SUCCESS') {
      console.log(red(`${android ? 'Publication' : 'Déploiement'} en échec (Jenkins : ${result}).${buildUrl ? ` Journal : ${buildUrl}console` : ''}`));
      process.exit(1);
    }
    if (android) {
      // Étiquette play-v<versionCode> posée là-bas par release.ps1 : rapatriée ici (notes de version du prochain envoi).
      spawnSync('git', ['fetch', '--quiet', `${host}:${dir}`, '+refs/tags/play-v*:refs/tags/play-v*'], { cwd: root, stdio: 'inherit' });
    }
    console.log(`\x1b[32m${android ? `Publié sur Google Play (piste ${track})` : 'API déployée'} : ${summary}\x1b[0m`);
  })
  .catch((e) => fail(`Erreur pendant le suivi de Jenkins : ${e.message}`));
