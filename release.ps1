# Publie une version sur Google Play : tests unitaires + tests d'interface, AAB signé, puis envoi sur la piste de test.
# Usage : .\release.ps1                     (un émulateur ou un téléphone doit être branché pour les tests d'interface)
#         .\release.ps1 -SkipDeviceTests
#         .\release.ps1 -Tested           (sans aucun test : le commit doit être celui marqué « android-tested » par
#                                     npm run test:remote -- android ; c'est ce que lance Jenkins, cf. README)
#         .\release.ps1 -Track alpha        (piste Play : internal [défaut], alpha = test fermé, beta, production)
#         .\release.ps1 -NoUpload           (prépare l'AAB sans l'envoyer)
#         .\release.ps1 -SkipApi            (API changée : prévenir seulement, sans la déployer)
#
# API (server/) : comparée à la version en ligne (/version). Si elle a changé, elle est testée (npm run test:all)
# puis déployée avec ses migrations (server/deploy.ps1) AVANT l'envoi de l'appli : une nouvelle version de l'appli
# ne doit jamais arriver sur les téléphones avant le serveur dont elle a besoin.
param(
    [switch]$SkipDeviceTests,
    # Version déjà testée (étiquette « android-tested ») : aucun test relancé ; l'API, si elle a changé, doit être
    # marquée « api-tested » sur ce même commit et part sans tests.
    [switch]$Tested,
    [switch]$NoUpload,
    [switch]$SkipApi,
    [string]$Track = 'internal'
)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

. (Join-Path $PSScriptRoot 'tools\java-home.ps1')
Set-AndroidJavaHome
if (-not (Test-Path keystore.properties)) {
    throw "keystore.properties absent : copie $env:USERPROFILE\.android-keys\mantrailing-keystore.properties ici (voir README)."
}
if (git status --porcelain) {
    throw 'Des modifications ne sont pas commitées : le versionCode (nombre de commits) ne serait pas unique.'
}
if ($Tested) {
    $androidTested = git rev-parse --verify --quiet 'refs/tags/android-tested^{commit}'
    if ("$androidTested".Trim() -ne (git rev-parse HEAD)) {
        throw "-Tested : ce commit n'est pas celui marqué « android-tested » ($androidTested) : lancer npm run test:remote -- android (dans server/)."
    }
    $SkipDeviceTests = $true
    Write-Host 'Version marquée « android-tested » : aucun test relancé.'
}

# Clé du compte de service Google Play (voir README) : chemin « playApiKey » de keystore.properties, sinon
# emplacement par défaut. Vérifiée avant les tests pour ne pas les lancer pour rien.
$playKey = (Get-Content keystore.properties | Where-Object { $_ -match '^\s*playApiKey\s*=' } | Select-Object -First 1) -replace '^\s*playApiKey\s*=\s*', ''
if (-not $playKey) { $playKey = "$env:USERPROFILE\.android-keys\mantrailing-play-api.json" }
if (-not $NoUpload -and -not (Test-Path $playKey)) {
    throw "Clé d'API Google Play absente ($playKey) : voir README, ou relancer avec -NoUpload."
}

if (-not $Tested) {
    node --test 'tools/*.test.mjs'
    if ($LASTEXITCODE -ne 0) { throw "Tests des outils en échec : rien n'est à envoyer." }
}

$gradleTasks = if ($Tested) { @('clean', 'bundleRelease') } else { @('clean', 'testDebugUnitTest', 'bundleRelease') }
& .\gradlew.bat @gradleTasks --console=plain
if ($LASTEXITCODE -ne 0) { throw "Échec (code $LASTEXITCODE) : rien n'est à envoyer." }

if (-not $SkipDeviceTests) {
    $adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
    # Tests d'interface sur l'ÉMULATEUR seulement : la désinstallation ci-dessous viderait l'appli d'un vrai téléphone
    # branché en USB (pistes, recherches, chiens). ANDROID_SERIAL limite aussi Gradle à cet appareil.
    $emulator = & $adb devices | Select-String '^(emulator-\d+)\s+device' | ForEach-Object { $_.Matches[0].Groups[1].Value } | Select-Object -First 1
    if (-not $emulator) { throw "Aucun émulateur démarré : lance-le (tests d'interface jamais sur un téléphone branché), ou -SkipDeviceTests." }
    $env:ANDROID_SERIAL = $emulator
    Write-Host "Tests d'interface sur $emulator"
    # Une version signée différemment (release) déjà installée empêcherait l'installation des tests.
    & $adb -s $emulator uninstall app.mantrailing 2>&1 | Out-Null
    # Écran allumé pendant les tests : en veille, les tests d'interface échouent tous.
    & $adb -s $emulator shell svc power stayon true
    & $adb -s $emulator shell input keyevent 224
    & $adb -s $emulator shell wm dismiss-keyguard
    $results = 'app\build\outputs\androidTest-results\connected'
    foreach ($attempt in 1, 2) {
        & .\gradlew.bat connectedDebugAndroidTest --console=plain
        if ($LASTEXITCODE -ne 0) { throw "Tests d'interface en échec (code $LASTEXITCODE) : rien n'est à envoyer." }
        # L'émulateur rate parfois le lancement juste après une installation (« failed to attach ») : on réessaie une fois.
        $notStarted = Get-ChildItem $results -Recurse -Filter 'TEST-*.xml' | Select-String -Quiet 'Instrumentation run failed'
        if (-not $notStarted) { break }
        Write-Host "L'instrumentation n'a pas démarré, nouvel essai..."
    }
}

# Gradle peut finir en succès sans avoir lancé de test : on vérifie les rapports.
function Assert-Tests($dir, $label) {
    $suites = Get-ChildItem $dir -Recurse -Filter 'TEST-*.xml' -ErrorAction SilentlyContinue | ForEach-Object {
        $x = [xml](Get-Content $_.FullName)
        if ($x.testsuites) { $x.testsuites.testsuite } else { $x.testsuite }
    }
    $total = ($suites | Measure-Object -Property tests -Sum).Sum
    $bad = ($suites | ForEach-Object { [int]$_.failures + [int]$_.errors } | Measure-Object -Sum).Sum
    if (-not $total -or $bad) { throw "$label : $total tests, $bad en échec. Rien n'est à envoyer." }
    Write-Host "$label : $total tests OK"
}
if (-not $Tested) { Assert-Tests 'app\build\test-results\testDebugUnitTest' 'Tests unitaires' }
if (-not $SkipDeviceTests) { Assert-Tests 'app\build\outputs\androidTest-results\connected' "Tests d'interface" }

$version = git rev-list --count HEAD
$out = "release\mantrailing-v$version.aab"
New-Item -ItemType Directory -Force release | Out-Null
Copy-Item 'app\build\outputs\bundle\release\app-release.aab' $out -Force

# ----- API : déployée avant l'appli si server/ a changé depuis la version en ligne -----
function Get-ApiState {
    $apiUrl = ((Get-Content gradle.properties | Where-Object { $_ -match '^\s*mantrailing\.apiUrl\s*=' }) -replace '^[^=]*=\s*', '').Trim()
    $live = try { (Invoke-RestMethod "$apiUrl/version" -TimeoutSec 20).commit } catch { $null }
    if (-not $live) { return @{ Url = $apiUrl; Live = $null; Changed = $true; Why = "version en ligne illisible ($apiUrl/version)" } }
    git cat-file -e "$live^{commit}" 2>$null
    if ($LASTEXITCODE -ne 0) { return @{ Url = $apiUrl; Live = $live; Changed = $true; Why = "commit en ligne $live inconnu de ce dépôt" } }
    git diff --quiet $live HEAD -- server
    if ($LASTEXITCODE -eq 0) { return @{ Url = $apiUrl; Live = $live; Changed = $false; Why = "identique à la version en ligne ($live)" } }
    $files = (git diff --name-only $live HEAD -- server | Measure-Object).Count
    return @{ Url = $apiUrl; Live = $live; Changed = $true; Why = "$files fichier(s) de server/ modifié(s) depuis $live" }
}
$api = Get-ApiState
$apiSummary = "API : $($api.Why), rien à déployer."
if ($api.Changed) {
    if ($SkipApi -or $NoUpload) {
        $apiSummary = "⚠ API À DÉPLOYER : $($api.Why). Lancer : cd server; npm run test:all; puis .\server\deploy.ps1"
        Write-Warning $apiSummary
    } else {
        if ($Tested) {
            # Version déjà testée : l'API part sans tests, à condition d'être marquée « api-tested » sur ce commit.
            Write-Host "`nAPI : $($api.Why) : déploiement de la version testée avant l'envoi de l'appli."
            $mainRepo = (git worktree list --porcelain | Select-Object -First 1) -replace '^worktree ', ''
            $apiTested = git rev-parse --verify --quiet 'refs/tags/api-tested^{commit}'
            if ("$apiTested".Trim() -ne (git rev-parse HEAD)) {
                throw "L'API a changé mais n'est pas marquée « api-tested » sur ce commit : lancer npm run test:remote (dans server/), puis recommencer. Rien n'est envoyé."
            }
        } else {
            Write-Host "`nAPI : $($api.Why) : tests puis déploiement avant l'envoi de l'appli."
            # Tests et étiquette « api-tested » dans le dépôt principal (ses dépendances npm y sont installées) :
            # le commit marqué doit être celui qui part sur Google Play.
            $mainRepo = (git worktree list --porcelain | Select-Object -First 1) -replace '^worktree ', ''
            Push-Location (Join-Path $mainRepo 'server')
            try {
                npm run test:all
                if ($LASTEXITCODE -ne 0) { throw "Tests de l'API en échec : ni l'API ni l'appli ne sont envoyées." }
            } finally { Pop-Location }
            $tested = git rev-parse api-tested
            if ($tested -ne (git rev-parse HEAD)) {
                throw "La version testée de l'API ($($tested.Substring(0,7))) n'est pas celle de cette publication (dépôt principal pas à jour, ou server/ modifié sans commit) : rien n'est envoyé."
            }
        }
        pwsh -NoProfile -File (Join-Path $mainRepo 'server\deploy.ps1')
        if ($LASTEXITCODE -ne 0) { throw "Déploiement de l'API en échec : l'appli n'est pas envoyée (l'AAB reste dans $out)." }
        $apiSummary = "API déployée (migrations comprises) : $($api.Why)."
    }
}

if ($NoUpload) {
    Write-Host "`nPrêt : $out (versionCode $version), non envoyé."
    Write-Host $apiSummary
    return
}

# Notes de version : titres des commits depuis le dernier envoi.
$previous = git describe --tags --match 'play-v*' --abbrev=0 2>$null
$range = if ($previous) { "$previous..HEAD" } else { 'HEAD' }
$notes = (git log $range --no-merges --format='- %s' -n 15) -join "`n"

node tools/play-publish.mjs --aab $out --key $playKey --track $Track --notes $notes
if ($LASTEXITCODE -ne 0) { throw "Envoi sur Google Play en échec : l'AAB reste disponible dans $out." }

git tag -f "play-v$version" | Out-Null
# Étiquette poussée sur GitHub : la publication planifiée de Jenkins s'y repère (appli changée depuis ?) et les
# notes de la suivante partent de là, quelle que soit la machine qui publie.
git push --quiet --force origin "refs/tags/play-v${version}:refs/tags/play-v${version}" 2>$null
if ($LASTEXITCODE) { Write-Warning "Étiquette play-v$version non poussée sur GitHub : à pousser à la main (git push origin play-v$version)." }
Write-Host "`nPublié : versionCode $version sur la piste « $Track » (tag play-v$version)."
Write-Host $apiSummary
