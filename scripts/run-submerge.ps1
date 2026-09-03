# Orebit headless EYE-SUBMERSION TRUTH HARNESS (mc-1.21 era, Fabric).
# Location: <repo>/scripts/run-submerge.ps1, templates in <repo>/scripts/submerge/.
#
# What it answers: at which fluid AMOUNT does vanilla actually put the bot's eyes under water and grant
# Pose.SWIMMING -- and does that match MovementContext.EYE_SUBMERGE_MIN_AMOUNT, the bar the planner uses
# before it will emit a StartSprintSwim?
#
# Why it exists: the 2026-09-03 census flagship wedged at (1766,20,1944) with StartSprintSwim held at wp0
# for ~30,000 ticks, pose STANDING, sprint off. The head cell there measured amount 6 -- EXACTLY the
# planner's bar -- so the wedge sits precisely on the threshold. The site is beside a live water/lava
# interface and is therefore nondeterministic (the owner found lava where the saved region had air), so
# saved-world forensics cannot settle it. This builds the geometry itself and measures vanilla directly.
#
# The fixture is a sealed 2-deep trench: bottom row all source water, top row fed by ONE source and left to
# spread, so the cell at distance d settles at amount 8-d. The harness READS BACK what it actually built
# and keys every verdict to the measured amount, never the intended one.
#
# What it does:
#   1. resets run/submerge to a deterministic state (deletes the flat world, drops the templates,
#      clears the stale result file),
#   2. runs :fabric:<ver>:runSubmerge (dedicated server, headless),
#   3. prints run/submerge/orebit-submerge-result.properties (the truth table).
#
# Exit codes: 0 = ran and planner/physics AGREE on every column, 1 = ran with mismatches (read the table --
# a row with plannerEmit=true and pose!=SWIMMING is the wedge, reproduced), 2 = no result file
# (crash / hook never armed; check run/submerge/logs/latest.log for [Orebit/submerge] lines).
# Requires JAVA_HOME -> JDK 21 (the 1.21.11 node).  Windows PowerShell 5.1 compatible.

param(
    [string]$McVersion = "1.21.11"
)

$ErrorActionPreference = "Stop"

$repo = Split-Path -Parent $PSScriptRoot
$runDir = Join-Path $repo "run\submerge"
$templates = Join-Path $PSScriptRoot "submerge"
$resultFile = Join-Path $runDir "orebit-submerge-result.properties"

# ---- 1. Deterministic run-dir state ----------------------------------------------------------
New-Item -ItemType Directory -Force -Path (Join-Path $runDir "config") | Out-Null
$world = Join-Path $runDir "world"
if (Test-Path $world) {
    Write-Host "[submerge] deleting previous world (fresh flat gen)"
    Remove-Item -Recurse -Force $world
}
if (Test-Path $resultFile) { Remove-Item -Force $resultFile }

Copy-Item (Join-Path $templates "server.properties") (Join-Path $runDir "server.properties") -Force
Copy-Item (Join-Path $templates "eula.txt")          (Join-Path $runDir "eula.txt") -Force
Copy-Item (Join-Path $templates "orebit.properties") (Join-Path $runDir "config\orebit.properties") -Force

# ---- 2. Run -----------------------------------------------------------------------------------
$gradleArgs = @(":fabric:${McVersion}:runSubmerge")

Push-Location $repo
try {
    Write-Host "[submerge] re-asserting active Stonecutter project ($McVersion)"
    & (Join-Path $repo "gradlew.bat") "Set active project to $McVersion"
    if ($LASTEXITCODE -ne 0) { Write-Error "Set active project failed"; exit 2 }

    Write-Host "[submerge] launching headless server: gradlew $($gradleArgs -join ' ')"
    & (Join-Path $repo "gradlew.bat") @gradleArgs
    Write-Host "[submerge] gradle exited with code $LASTEXITCODE"
} finally {
    Pop-Location
}

# ---- 3. Report --------------------------------------------------------------------------------
if (-not (Test-Path $resultFile)) {
    Write-Error ("no result file at $resultFile -- the server crashed or the hook never armed. " +
                 "Check run/submerge/logs/latest.log for [Orebit/submerge] lines.")
    exit 2
}

Write-Host ""
Write-Host "===== Orebit eye-submersion truth table ====="
Get-Content $resultFile | ForEach-Object { Write-Host "  $_" }
Write-Host "============================================"

$mismatchLine = (Get-Content $resultFile | Where-Object { $_ -match "^mismatches=(\d+)$" } | Select-Object -First 1)
if ($mismatchLine -match "^mismatches=0$") { exit 0 }
exit 1
