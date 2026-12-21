# Tests de l'appli Android sur la machine de test, lancés par le job Jenkins « tests-mantrailing-android »
# (tools/jenkins/tests-android.xml), lui-même lancé par `npm run test:remote -- android` (dans server/).
#
#   -Step unit    tests unitaires (gradlew testDebugUnitTest)
#   -Step device  tests d'interface sur un émulateur démarré pour l'occasion, sans fenêtre, puis éteint : jamais sur
#                 un téléphone (la désinstallation viderait l'appli), comme release.ps1
#
# Prérequis de la machine (README, « Tests sur la machine de test ») : JDK 17+, SDK Android (ANDROID_HOME) avec
# l'image système de l'émulateur, l'AVD CI_Phone, et la Plateforme de l'hyperviseur Windows activée.
param(
    [Parameter(Mandatory)][ValidateSet('unit', 'device')][string]$Step,
    [string]$Avd = 'CI_Phone',
    [int]$Port = 5580
)

$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot)

# Jenkins garde l'environnement de son démarrage : JAVA_HOME et ANDROID_HOME relus dans les variables du compte
# s'ils manquent ou pointent vers un dossier absent.
foreach ($name in 'JAVA_HOME', 'ANDROID_HOME') {
    $value = [Environment]::GetEnvironmentVariable($name, 'Process')
    if (-not $value -or -not (Test-Path $value)) {
        Set-Item "env:$name" ([Environment]::GetEnvironmentVariable($name, 'User'))
    }
}
. "$PSScriptRoot\java-home.ps1"
Set-AndroidJavaHome
if (-not $env:ANDROID_HOME -or -not (Test-Path $env:ANDROID_HOME)) { $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk" }
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
Write-Host "JAVA_HOME=$env:JAVA_HOME  ANDROID_HOME=$env:ANDROID_HOME"

function Invoke-Gradle {
    & .\gradlew.bat @args --console=plain
    if ($LASTEXITCODE -ne 0) { throw "gradlew $args : échec (code $LASTEXITCODE)." }
}

# Gradle peut finir en succès sans avoir lancé de test : on vérifie les rapports.
function Assert-Tests($dir, $label) {
    $suites = Get-ChildItem $dir -Recurse -Filter 'TEST-*.xml' -ErrorAction SilentlyContinue | ForEach-Object {
        $x = [xml](Get-Content $_.FullName)
        if ($x.testsuites) { $x.testsuites.testsuite } else { $x.testsuite }
    }
    $total = ($suites | Measure-Object -Property tests -Sum).Sum
    $bad = ($suites | ForEach-Object { [int]$_.failures + [int]$_.errors } | Measure-Object -Sum).Sum
    if (-not $total -or $bad) { throw "$label : $total tests, $bad en échec." }
    Write-Host "$label : $total tests OK" -ForegroundColor Green
}

if ($Step -eq 'unit') {
    Invoke-Gradle testDebugUnitTest
    Assert-Tests 'app\build\test-results\testDebugUnitTest' 'Tests unitaires'
    return
}

$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
$serial = "emulator-$Port"
$env:ANDROID_SERIAL = $serial
# Émulateur neuf à chaque passage (-wipe-data, sans instantané) : aucun reste d'un passage précédent. Rendu par la carte
# graphique (-gpu host, comme l'émulateur d'Android Studio) : en rendu logiciel (swiftshader), MapLibre plante (SIGSEGV
# dans le Snapshotter, test OpenGpxFileTest).
Write-Host "Démarrage de l'émulateur $Avd ($serial)…"
$emu = Start-Process -PassThru -NoNewWindow -FilePath (Join-Path $env:ANDROID_HOME 'emulator\emulator.exe') `
    -ArgumentList '-avd', $Avd, '-port', $Port, '-no-window', '-no-audio', '-no-boot-anim', '-no-snapshot', '-wipe-data', '-gpu', 'host' `
    -RedirectStandardOutput "$env:TEMP\mantrailing-emulator.log" -RedirectStandardError "$env:TEMP\mantrailing-emulator.err"
try {
    $deadline = (Get-Date).AddMinutes(6)
    while ((& $adb -s $serial shell getprop sys.boot_completed 2>$null) -ne '1') {
        if ($emu.HasExited) { Get-Content "$env:TEMP\mantrailing-emulator.err", "$env:TEMP\mantrailing-emulator.log" -Tail 30 -ErrorAction SilentlyContinue; throw "L'émulateur s'est arrêté au démarrage (code $($emu.ExitCode))." }
        if ((Get-Date) -gt $deadline) { throw "L'émulateur n'a pas fini de démarrer en 6 minutes." }
        Start-Sleep 5
    }
    Write-Host "Émulateur prêt."
    # Écran allumé pendant les tests : en veille, les tests d'interface échouent tous.
    & $adb -s $serial shell svc power stayon true
    & $adb -s $serial shell input keyevent 224
    & $adb -s $serial shell wm dismiss-keyguard
    $results = 'app\build\outputs\androidTest-results\connected'
    foreach ($attempt in 1, 2) {
        Invoke-Gradle connectedDebugAndroidTest
        # L'émulateur rate parfois le lancement juste après une installation (« failed to attach ») : un nouvel essai.
        $notStarted = Get-ChildItem $results -Recurse -Filter 'TEST-*.xml' | Select-String -Quiet 'Instrumentation run failed'
        if (-not $notStarted) { break }
        Write-Host "L'instrumentation n'a pas démarré, nouvel essai…"
    }
    Assert-Tests $results "Tests d'interface"
} finally {
    & $adb -s $serial emu kill 2>&1 | Out-Null
    if (-not $emu.WaitForExit(30000)) { Stop-Process -Id $emu.Id -Force -ErrorAction SilentlyContinue }
}
