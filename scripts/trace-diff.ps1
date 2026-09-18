# Orebit trace-oracle ARM DIFF (mc-1.21 era). Pair with scripts/trace-oracle.ps1.
#
# Whole-file byte comparison of two arms' trace-oracle directories:
#   <repo>/versions/<ver>/build/trace-oracle/<A>/*.txt   vs   .../<B>/*.txt
# (the _manifest.txt provenance file is skipped). Prints one line per scenario — SAME (with the arm's
# expansion counts from the footer) or DIFF with the first differing line number and both versions of that
# line — plus MISSING for a scenario present on one side only, then a summary.
#
# Usage:
#   scripts/trace-diff.ps1 -A base -B deep4
#   scripts/trace-diff.ps1 -A base1 -B base2 -Dir <some other trace-oracle root>
#
# Exit code: 0 = every scenario SAME, 1 = at least one DIFF or MISSING, 2 = an arm directory does not exist.
# Windows PowerShell 5.1 compatible.

param(
    [Parameter(Mandatory = $true)][string]$A,
    [Parameter(Mandatory = $true)][string]$B,
    [string]$McVersion = "1.21.11",
    [string]$Dir = ""
)

$ErrorActionPreference = "Stop"

$repo = Split-Path -Parent $PSScriptRoot
if ($Dir -eq "") { $Dir = Join-Path $repo "versions\$McVersion\build\trace-oracle" }
$dirA = Join-Path $Dir $A
$dirB = Join-Path $Dir $B
if (-not (Test-Path $dirA)) { Write-Error "arm A directory not found: $dirA"; exit 2 }
if (-not (Test-Path $dirB)) { Write-Error "arm B directory not found: $dirB"; exit 2 }

function Get-Expansions([string]$path) {
    $r = Select-String -Path $path -Pattern '^# result expansions=(\d+)' | ForEach-Object { $_.Matches[0].Groups[1].Value }
    if ($r.Count -eq 0) { return "?" }
    return ($r -join "/")
}

# First differing line (1-based) between two files, streamed so a multi-MB FLOOD trace is not held twice.
function Find-FirstDiff([string]$pa, [string]$pb) {
    $ea = [System.IO.File]::ReadLines($pa).GetEnumerator()
    $eb = [System.IO.File]::ReadLines($pb).GetEnumerator()
    $n = 0
    try {
        while ($true) {
            $ha = $ea.MoveNext(); $hb = $eb.MoveNext()
            $n++
            if (-not $ha -and -not $hb) { return $null }
            $la = if ($ha) { $ea.Current } else { "<EOF>" }
            $lb = if ($hb) { $eb.Current } else { "<EOF>" }
            if ($la -cne $lb) { return @{ line = $n; a = $la; b = $lb } }
        }
    } finally {
        $ea.Dispose(); $eb.Dispose()
    }
}

$filesA = Get-ChildItem -Path $dirA -Filter "*.txt" | Where-Object { $_.Name -notlike "_*" } | Sort-Object Name
$filesB = Get-ChildItem -Path $dirB -Filter "*.txt" | Where-Object { $_.Name -notlike "_*" } | Sort-Object Name
$namesB = @{}
foreach ($f in $filesB) { $namesB[$f.Name] = $true }

$same = 0; $diff = 0; $missing = 0
Write-Host "===== trace-diff: A='$A' vs B='$B' ($Dir) ====="
foreach ($fa in $filesA) {
    $pb = Join-Path $dirB $fa.Name
    $name = $fa.BaseName
    if (-not (Test-Path $pb)) {
        Write-Host ("  {0,-12} MISSING in B" -f $name); $missing++; continue
    }
    $namesB.Remove($fa.Name)
    $ba = [System.IO.File]::ReadAllBytes($fa.FullName)
    $bb = [System.IO.File]::ReadAllBytes($pb)
    $equal = ($ba.Length -eq $bb.Length) -and [System.Linq.Enumerable]::SequenceEqual([byte[]]$ba, [byte[]]$bb)
    if ($equal) {
        Write-Host ("  {0,-12} SAME   expansions={1}  bytes={2}" -f $name, (Get-Expansions $fa.FullName), $ba.Length)
        $same++
    } else {
        $d = Find-FirstDiff $fa.FullName $pb
        $where = if ($null -eq $d) { "(byte-different but line-identical: line endings?)" } else { "first diff at line $($d.line)" }
        Write-Host ("  {0,-12} DIFF   expansions A={1} B={2}  {3}" -f $name, (Get-Expansions $fa.FullName), (Get-Expansions $pb), $where)
        if ($null -ne $d) {
            Write-Host ("               A: {0}" -f $d.a)
            Write-Host ("               B: {0}" -f $d.b)
        }
        $diff++
    }
}
foreach ($n in ($namesB.Keys | Sort-Object)) {
    Write-Host ("  {0,-12} MISSING in A" -f ([System.IO.Path]::GetFileNameWithoutExtension($n))); $missing++
}
Write-Host "  same=$same diff=$diff missing=$missing"
Write-Host "================================================"
if ($diff -eq 0 -and $missing -eq 0) { exit 0 }
exit 1
