// Suit, dans Jenkins, les tests du code poussé sur GitHub (cf. server/README.md « Flux : du poste à la prod ») : le job
// « tests-mantrailing-api » et « tests-mantrailing-android » surveillent main toutes les 2 minutes et lancent les tests sur la machine de test à chaque
// nouveau commit ; si tout est vert, il pose son étiquette et la pousse sur GitHub.
//
// Ce script ne lance rien en temps normal : il retrouve le passage qui teste HEAD (ou un commit plus récent qui le
// contient) et affiche son journal au fil de l'eau. Si aucun passage n'apparaît dans les 6 minutes (surveillance
// arrêtée ?), il le lance lui-même. HEAD doit être poussé : seul le code de GitHub est testé.
//
// Le job est mis à jour depuis sa définition versionnée à chaque lancement : c'est ce fichier qu'on modifie, pas la
// configuration dans Jenkins (elle serait écrasée).
//
// Variables d'environnement de ce poste :
//   TEST_REMOTE      machine de test (celle de Jenkins), ex. djksp@192.168.1.149
//   JENKINS_USER, JENKINS_TOKEN  compte Jenkins et son jeton d'API (Jenkins → son nom → Security → API Token)
//   JENKINS_URL      défaut : http://<machine de TEST_REMOTE>:8090
//
// Usage (dans server/ ; Ctrl+C arrête seulement le suivi : les tests continuent dans Jenkins) :
//   npm run test:remote              tests de l'API (job tests-mantrailing-api), étiquette « api-tested »
//   npm run test:remote -- android   tests de l'appli Android, unitaires puis d'interface sur un émulateur de la machine
//                                    de test (job tests-mantrailing-android), étiquette « android-tested »
// (Même outil que dans les autres projets, recopié : les projets restent indépendants.)
const { execSync, spawnSync } = require('child_process');
const path = require('path');
const {
  jenkinsConfig,
  jenkinsApi,
  installJob,
  startBuild,
  listBuilds,
  followBuild,
  fail,
  red,
  yellow,
  sleep,
} = require('./jenkins-client');

const root = path.join(__dirname, '..', '..');
const git = (args) => execSync(`git ${args}`, { cwd: root, encoding: 'utf8' }).trim();
const isAncestor = (a, b) =>
  spawnSync('git', ['merge-base', '--is-ancestor', a, b], { cwd: root }).status === 0;

const TARGETS = {
  api: { job: 'tests-mantrailing-api', xml: path.join(root, 'server', 'jenkins', 'tests.xml'), tag: 'api-tested' },
  android: { job: 'tests-mantrailing-android', xml: path.join(root, 'tools', 'jenkins', 'tests-android.xml'), tag: 'android-tested' },
};
const name = process.argv[2] ?? 'api';
if (!TARGETS[name]) fail(`Cible inconnue : ${name} (${Object.keys(TARGETS).join(' ou ')}).`);
const { job: JOB, xml: JOB_XML, tag: TAG } = TARGETS[name];
const host = process.env.TEST_REMOTE;
if (!host) fail("TEST_REMOTE n'est pas défini (ex. djksp@192.168.1.149).");
const jenkins = jenkinsConfig(host);

try {
  git('fetch --quiet origin +refs/heads/main:refs/remotes/origin/main');
} catch {
  fail('GitHub injoignable : impossible de savoir si le code est poussé.');
}
spawnSync('git', ['fetch', '--quiet', '--force', 'origin', `+refs/tags/${TAG}:refs/tags/${TAG}`], { cwd: root });
const head = git('rev-parse HEAD');
if (!isAncestor(head, 'origin/main')) {
  fail(
    `${git('log -1 --format="%h — %s"')} n'est pas sur GitHub (main) : seul le code poussé est testé. Pousser d'abord (git push).`,
  );
}
if (git('status --porcelain --untracked-files=no'))
  console.log(yellow('⚠ Modifications non commitées : elles ne sont pas testées (seul le code poussé l’est).'));
console.log(`Commit à tester : ${git('log -1 --format="%h — %s"')}`);

const tagged = spawnSync('git', ['rev-parse', '--verify', '--quiet', `refs/tags/${TAG}^{commit}`], {
  cwd: root,
  encoding: 'utf8',
}).stdout.trim();
if (tagged && isAncestor(head, tagged)) {
  console.log(`\x1b[32mDéjà testé : « ${TAG} » (GitHub) = ${git(`log -1 --format="%h — %s" ${tagged}`)}\x1b[0m`);
  process.exit(0);
}

(async () => {
  const client = jenkinsApi(jenkins, 'les tests');
  await installJob(client, JOB, JOB_XML);
  // Passage qui teste HEAD ou un commit plus récent de main (nom affiché : « #12 1a2b3c4d »).
  const covering = (builds) =>
    builds.find((b) => {
      const m = /^#\d+ ([0-9a-f]{7,40})$/.exec(b.displayName ?? '');
      return (
        m &&
        spawnSync('git', ['cat-file', '-e', `${m[1]}^{commit}`], { cwd: root }).status === 0 &&
        isAncestor(head, m[1])
      );
    });
  const deadline = Date.now() + 6 * 60_000;
  let number = null;
  let waiting = false;
  while (number === null) {
    const { builds, inQueue } = await listBuilds(client, JOB);
    const build = covering(builds);
    if (build) number = build.number;
    else if (Date.now() > deadline && !inQueue && !builds.some((b) => b.building)) {
      console.log(yellow('Aucun passage de Jenkins pour ce commit depuis 6 minutes : lancé ici.'));
      number = await startBuild(client, JOB, { COMMIT: '' });
      if (number === null) fail('Passage annulé dans Jenkins.');
    } else {
      if (!waiting)
        console.log(
          'En attente du passage Jenkins de ce commit (surveillance de GitHub toutes les 2 minutes, ou passage en cours)…',
        );
      waiting = true;
      await sleep(15_000);
    }
  }

  const { result, buildUrl } = await followBuild(client, jenkins, JOB, number);
  if (result !== 'SUCCESS') {
    console.log(
      red(`Tests en échec sur la machine de test (Jenkins : ${result}).${buildUrl ? ` Journal : ${buildUrl}console` : ''}`),
    );
    console.log(
      yellow(
        'À corriger, pousser, puis prévenir les autres agents qui travaillent sur ce dépôt de récupérer la correction (git pull).',
      ),
    );
    process.exit(1);
  }
  spawnSync('git', ['fetch', '--quiet', '--force', 'origin', `+refs/tags/${TAG}:refs/tags/${TAG}`], { cwd: root });
  console.log(`\x1b[32m« ${TAG} » (GitHub) = ${git(`log -1 --format="%h — %s" ${TAG}`)}\x1b[0m`);
})().catch((e) => fail(`Erreur pendant le suivi de Jenkins : ${e.message}`));
