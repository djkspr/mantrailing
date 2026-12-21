# Mantrailing

Application Android d'entraînement au mantrailing : enregistre la piste du traceur, récupère la trace du chien
(collier Tractive ou Weenect, GPS du téléphone ou fichier GPX) et superpose les deux pour analyser son travail.

## Application Android (`app/`)

Kotlin + Jetpack Compose, carte MapLibre (fonds IGN plan / photos aériennes, OSM via CARTO).

Fonctionnalités (détail pour l'utilisateur : écran « Aide » de l'appli, `ui/HelpScreen.kt`) :
- **pose de la piste** au GPS du téléphone (service au premier plan, écran éteint), tracé et distance en direct,
  signalements du traceur (danger, point d'attention…) ;
- **recherche** sur une piste choisie, masquée pendant le travail ; trace du chien par collier **Tractive** (mode
  LIVE) ou **Weenect** (super live) — API non officielles, seul un jeton est conservé — ou GPS du téléphone ;
  notes rapides pendant la recherche ;
- **bilan** : piste et trace superposées, écarts, piste couverte, arrivée, notes placées ; **météo** Open-Meteo ;
- **carnet d'entraînement** (traceur, objet odorant, terrain, difficultés, note) et **progrès** de chaque chien ;
- **mode formateur** : piste visible avec un couloir, alerte (vibration) quand l'équipe en sort ;
- **mode coach** : un membre de l'équipe note la recherche depuis son téléphone, en direct (trace du chien sur sa carte,
  notes reçues par le maître-chien) ou sans réseau (notes rattachées ensuite à la recherche) ;
- **cartes hors ligne** (zones IGN téléchargées avec l'OfflineManager de MapLibre) ;
- **import GPX** (Garmin…, ou fichier ouvert directement avec l'appli), **export** rapport PDF et fichier GPX ;
- plusieurs chiens, **sauvegarde en ligne** facultative et **équipes** (API `server/`, voir plus bas) : piste posée sur le
  téléphone du traceur annoncée aux autres membres par notification, piste associée après coup à une recherche ;
- tour guidé au premier lancement, aide intégrée, séance de démonstration, mises à jour proposées à l'ouverture ;
- **signaler un problème** (Paramètres) : bug ou idée, avec capture d'écran facultative, envoyé sans compte à
  `POST /feedback` de l'API qui en fait un ticket GitHub (public) de ce dépôt. Côté serveur : `GITHUB_TOKEN` dans le
  `.env` (jeton à accès fin limité à ce dépôt, droit « Issues : lecture et écriture ») ; sans lui, « indisponible ».

### Construire et tester

Ouvrir le dossier dans Android Studio, ou en ligne de commande (JDK d'Android Studio) :

```sh
./gradlew testDebugUnitTest          # tests unitaires (API Tractive simulée, statistiques, période)
./gradlew connectedDebugAndroidTest  # tests d'interface : sur l'ÉMULATEUR seulement (ils vident l'appli d'un téléphone)
./gradlew installDebug               # installer sur le téléphone
```

### Tests sur la machine de test (Jenkins)

`npm run test:remote -- android` (dans `server/`) envoie l'état exact du dossier de travail à la machine de test,
où le job Jenkins **`tests-mantrailing-android`** lance les tests unitaires puis les tests d'interface sur un
émulateur démarré pour l'occasion (sans fenêtre, effacé à chaque passage) et éteint à la fin. Sortie au fil de l'eau
dans le terminal, journal, résultats par test et rapports Gradle gardés sur
http://192.168.1.149:8090/job/tests-mantrailing-android/. Si tout passe sur un dépôt propre, l'étiquette
`android-tested` est posée sur ce poste : c'est la version que publie `npm run deploy:remote -- android`. Déroulé : `tools/test-android-ci.ps1` ; job : `tools/jenkins/tests-android.xml` (renvoyé à Jenkins à chaque
lancement). Un seul passage lourd à la fois sur la machine (verrou partagé avec les tests navigateur des autres
projets). Configuration du poste : celle de l'API (`server/README.md`, « Tests sur la machine de test »).

Machine de test (installé le 2026-12-21) : JDK 21 (Temurin, `JAVA_HOME`), SDK Android dans
`%LOCALAPPDATA%\Android\Sdk` (`ANDROID_HOME` ; platform-tools, platforms;android-37.0, build-tools;36.1.0, emulator,
system-images;android-36.1;google_apis_playstore;x86_64), AVD `CI_Phone` (medium_phone) et la Plateforme de
l'hyperviseur Windows (`emulator -accel-check` : « WHPX … usable »). Nouvelle plateforme demandée par Gradle :
`sdkmanager "platforms;android-NN"` là-bas.

### Publier par Jenkins (sans relancer les tests)

`npm run deploy:remote -- android` (dans `server/`, option `--track=alpha` etc.) publie sur Google Play la version marquée
`android-tested`, depuis la machine de test : job Jenkins **`publication-mantrailing-android`**, qui lance
`release.ps1 -Tested` (AUCUN test relancé ; AAB signé avec la clé de `~/.android-keys` de la machine, envoi par le
compte de service de `C:\Users\djksp\keys`). Si l'API a changé depuis la version en ligne, elle part d'abord, à
condition d'être marquée `api-tested` sur le même commit (sinon rien n'est envoyé). L'étiquette `play-v<versionCode>`
posée là-bas est rapatriée sur ce poste. Job : `tools/jenkins/publication-android.xml`, renvoyé à Jenkins à chaque
lancement.

### Publier sur le Play Store (tests internes)

Signature : clé d'envoi `%USERPROFILE%\.android-keys\mantrailing-upload.jks`, ses mots de passe dans
`mantrailing-keystore.properties` à côté. **À sauvegarder** (gestionnaire de mots de passe, clé USB) : sans elle,
il faut demander à Google de la réinitialiser. Pour construire, copier ce `.properties` à la racine du projet
sous le nom `keystore.properties` (non versionné).

```powershell
.\release.ps1               # tests (émulateur lancé), AAB signé, envoi sur la piste de test interne
.\release.ps1 -Track alpha  # autre piste : alpha (test fermé), beta, production
.\release.ps1 -NoUpload     # AAB seulement, dans release\
```

Le versionCode est le nombre de commits : il faut donc commiter entre deux envois. Les notes de version sont
les titres des commits depuis le dernier envoi ; un tag `play-v<N>` marque chaque version envoyée.

**Envoi automatique** (`tools/play-publish.mjs`, API Google Play Android Publisher) : il faut une clé de compte
de service, dont le chemin est donné par `playApiKey=` dans `keystore.properties` (par défaut
`%USERPROFILE%\.android-keys\mantrailing-play-api.json`). La clé du back-office des Brasseurs est réutilisée ;
pour en créer une nouvelle :
1. Google Cloud Console : créer un projet, activer « Google Play Android Developer API » ;
2. IAM > Comptes de service : créer un compte, puis Clés > Ajouter une clé > JSON ;
3. Play Console > Utilisateurs et autorisations : inviter l'email du compte de service, avec les droits
   « Publier en tests » (ou « Gérer les versions ») pour l'appli Mantrailing.

Tant que l'appli n'a jamais été publiée sur Google Play, l'API ne crée que des releases « brouillon » : le script
le détecte, il reste alors à cliquer « Examiner la release » dans la Play Console.

Politique de confidentialité : https://djkspr.github.io/mantrailing-site/politique-confidentialite.html
(source : dépôt public `mantrailing-site`, dans `..\mantrailing-site`). La mettre à jour à chaque nouvelle donnée
traitée (ex. GPS du téléphone pour la piste du traceur).

## API Tractive

Tractive n'a pas d'API publique : on utilise celle de leur appli (non officielle, référence : la bibliothèque
Python `aiotractive`), qui peut changer sans prévenir.

**Important :** hors mode LIVE, le collier n'envoie une position que toutes les quelques minutes.

### Script de test (`tools/tractive-probe.mjs`)

```sh
cp .env.example .env      # puis renseigner TRACTIVE_EMAIL / TRACTIVE_PASSWORD
node tools/tractive-probe.mjs                                   # aujourd'hui
node tools/tractive-probe.mjs --from 2026-11-16T09:00 --to 2026-11-16T12:00
```

Résultats dans `data/` (non versionné) : `positions-raw.json`, `trace.gpx`, `trace.html` (carte à ouvrir dans un navigateur).
