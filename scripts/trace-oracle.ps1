# Orebit cross-invocation TRACE ORACLE runner (mc-1.21 era).
# Location: <repo>/scripts/trace-oracle.ps1. Pair with scripts/trace-diff.ps1.
#
# Runs com.orebit.mod.worldmodel.pathing.TraceOracleTest ISOLATED in a fresh Gradle test worker (one arm per
# JVM — the standing A/B rule, and the MiningModel suite-order trap makes an in-suite run non-comparable):
#
#   ./gradlew :<ver>:test --tests "*TraceOracleTest*" --rerun -Ptraceoracle=true -Ptracearm=<Arm> [-Ptracepin.<Class>.<FIELD>=<v> ...]
#
# It writes one E/C trace file per PathfinderBenchmark scenario (22) plus a _manifest.txt to
#   <repo>/versions/<ver>/build/trace-oracle/<Arm>/<SCENARIO>.txt
# and prints each scenario's footer (expansions / partial / found / cost bits / steps) at the end.
#
# Usage:
#   scripts/trace-oracle.ps1 -Arm base
#   scripts/trace-oracle.ps1 -Arm deep4 -Pins "TraversalGrid.DEPTH_LAYOUT_BITS=true;Fall.DEEP_MODE=deep4"
#   scripts/trace-diff.ps1 -A base -B deep4
#
# -Pins is a ';'-separated list of <Class>.<FIELD>=<value>; each becomes -Ptracepin.<Class>.<FIELD>=<value>
# (public static boolean/int/long/float/double/String, class resolved in pathfinding.blockpathfinder,
# .movements and worldmodel.pathing, or fully qualified). Applied AFTER the test's own production-default pins.
#
# Exit code: gradle's (0 = the oracle wrote all files; non-zero = compile/test failure — read the output).
# Requires JDK 21 for the 1.21.11 node: -JavaHome defaults to the Temurin 21 install and is applied only if
# that directory exists (an already-correct JAVA_HOME is otherwise left alone). Windows PowerShell 5.1 compatible.

param(
    [Parameter(Mandatory = $true)][string]$Arm,
    [string]$Pins = "",
    [string]$McVersion = "1.21.11",
    [string]$JavaHome = "C:\Program Files\Eclipse Adoptium\jdk-21.0.11.10-hotspot"
)

$ErrorActionPreference = "Stop"

if ($Arm -notmatch '^[A-Za-z0-9_.-]+$') { throw "bad arm name '$Arm' (letters, digits, _ . - only)" }

$repo = Split-Path -Parent $PSScriptRoot
if (Test-Path $JavaHome) { $env:JAVA_HOME = $JavaHome }

$gradleArgs = @(":${McVersion}:test", "--tests", "*TraceOracleTest*", "--rerun",
                "-Ptraceoracle=true", "-Ptracearm=$Arm")
foreach ($pin in ($Pins -split ";")) {
    $p = $pin.Trim()
    if ($p -eq "") { continue }
    if ($p -notmatch '^[A-Za-z0-9_$.]+\.[A-Za-z0-9_$]+=.+$') { throw "bad pin '$p' (want <Class>.<FIELD>=<value>)" }
    $gradleArgs += "-Ptracepin.$p"
}

$outDir = Join-Path $repo "versions\$McVersion\build\trace-oracle\$Arm"

Push-Location $repo
try {
    Write-Host "[trace-oracle] arm=$Arm  JAVA_HOME=$env:JAVA_HOME"
    Write-Host "[trace-oracle] gradlew $($gradleArgs -join ' ')"
    & (Join-Path $repo "gradlew.bat") @gradleArgs
    $code = $LASTEXITCODE
    Write-Host "[trace-oracle] gradle exited with code $code"
} finally {
    Pop-Location
}

if (-not (Test-Path $outDir)) {
    Write-Error "no output dir at $outDir -- the oracle did not run (skipped? compile failure? MiningModel already baked?)"
    if ($code -eq 0) { exit 1 }
    exit $code
}

Write-Host ""
Write-Host "===== trace oracle: arm '$Arm' ($outDir) ====="
$files = Get-ChildItem -Path $outDir -Filter "*.txt" | Where-Object { $_.Name -notlike "_*" } | Sort-Object Name
foreach ($f in $files) {
    $results = Select-String -Path $f.FullName -Pattern '^# result (.*)$' | ForEach-Object { $_.Matches[0].Groups[1].Value }
    $name = $f.BaseName
    if ($results.Count -eq 0) { Write-Host ("  {0,-12} (no footer -- search did not complete?)" -f $name); continue }
    Write-Host ("  {0,-12} {1}" -f $name, ($results -join "  |  "))
}
Write-Host "  files: $($files.Count)"
Write-Host "================================================"
exit $code
