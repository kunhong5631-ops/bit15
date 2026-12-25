<#
.SYNOPSIS
  Checks Strat1's fair-value model against what actually settled, from the "Yolo RESULT" log lines.

.DESCRIPTION
  Reads logs/bit15-strat1/bit15-strat1.log plus the gzipped daily rollovers in its archive/ folder.
  Each "Yolo RESULT" line holds one calibration checkpoint (fair YES and both asks at N seconds left)
  and the market's result. For every checkpoint it prints, for the cheap side (ask <= 0.50):
    - win rate vs average ask vs average model fair, bucketed by ask and by model fair
    - a simulation of "buy if ask <= cap and fair - ask - fee >= minEdge" at $Stake per trade

  The simulation ignores Strat1's trend and price-range filters (they aren't in the RESULT line) and
  uses the per-contract taker fee 0.07 * p * (1 - p) without Kalshi's per-order round-up.

.EXAMPLE
  powershell -File scripts/analyze-strat1-calibration.ps1
  powershell -File scripts/analyze-strat1-calibration.ps1 -Checkpoints 180,120,30 -Stake 1
#>
param(
    [string]$LogDir = "logs/bit15-strat1",
    [int[]]$Checkpoints = @(180, 120, 30),
    [double]$Stake = 1.0
)

function Read-LogLines([string]$dir) {
    $lines = @()
    foreach ($gzPath in Get-ChildItem (Join-Path $dir "archive") -Filter *.gz -ErrorAction SilentlyContinue | Sort-Object Name) {
        $fs = [IO.File]::OpenRead($gzPath.FullName)
        $reader = New-Object IO.StreamReader(New-Object IO.Compression.GZipStream($fs, [IO.Compression.CompressionMode]::Decompress))
        $lines += ($reader.ReadToEnd() -split "`n")
        $reader.Close()
    }
    $current = Join-Path $dir "bit15-strat1.log"
    if (Test-Path $current) { $lines += Get-Content $current }
    return $lines
}

function Fee([double]$price) { 0.07 * $price * (1 - $price) }

# The checkpoint a line belongs to: the smallest one at or above its seconds-left (lines are logged up to 10s late)
function Checkpoint-Of([int]$secondsLeft) {
    $match = $Checkpoints | Where-Object { $secondsLeft -le $_ } | Sort-Object | Select-Object -First 1
    if ($null -eq $match) { return ($Checkpoints | Measure-Object -Maximum).Maximum }
    return $match
}

$rows = @{}
foreach ($line in Read-LogLines $LogDir) {
    if ($line -notmatch 'Yolo RESULT (\S+) -> (YES|NO) .*fair YES (\S+) at (\d+)s \| YES ask (\S+) NO ask (\S+) \| spot (\S+) strike (\S+)') { continue }
    $ticker = $matches[1]; $resultYes = $matches[2] -eq 'YES'; $fairYes = [double]$matches[3]
    $checkpoint = Checkpoint-Of ([int]$matches[4])
    $asks = @{ yes = $matches[5]; no = $matches[6] }
    $distance = [math]::Abs([double]$matches[7] - [double]$matches[8])
    foreach ($side in 'yes', 'no') {
        if ($asks[$side] -eq 'null') { continue }
        $ask = [double]$asks[$side]
        if ($ask -gt 0.5) { continue } # only the cheap side
        $rows["$ticker|$checkpoint|$side"] = [pscustomobject]@{
            ticker = $ticker; checkpoint = $checkpoint; side = $side; ask = $ask; distance = $distance
            fair = $(if ($side -eq 'yes') { $fairYes } else { 1 - $fairYes })
            won = ($side -eq 'yes') -eq $resultYes
        }
    }
}

function Show-Buckets($group, [string]$field, $edges) {
    for ($i = 0; $i -lt $edges.Count - 1; $i++) {
        $lo = $edges[$i]; $hi = $edges[$i + 1]
        $g = @($group | Where-Object { $_.$field -ge $lo -and $_.$field -lt $hi })
        if (-not $g.Count) { continue }
        $wins = @($g | Where-Object { $_.won }).Count
        "  {0} {1:N2}-{2:N2}: n={3,3} won={4,3} ({5,4:P0}) | avg ask {6:N3} | avg model fair {7:N3}" -f `
            $field, $lo, $hi, $g.Count, $wins, ($wins / $g.Count),
            ($g | ForEach-Object { $_.ask } | Measure-Object -Average).Average,
            ($g | ForEach-Object { $_.fair } | Measure-Object -Average).Average
    }
}

foreach ($checkpoint in $Checkpoints | Sort-Object -Descending) {
    $group = @($rows.Values | Where-Object { $_.checkpoint -eq $checkpoint })
    "=== T-$checkpoint : $($group.Count) markets with a cheap side ==="
    if (-not $group.Count) { continue }
    "By ask:"
    Show-Buckets $group 'ask' @(0, 0.03, 0.10, 0.25, 0.501)
    "By model fair:"
    Show-Buckets $group 'fair' @(0, 0.01, 0.05, 0.15, 0.35, 0.601)
    "Simulated: buy the cheap side if ask <= cap and fair - ask - fee >= minEdge, `$$Stake per trade"
    foreach ($cap in 0.025, 0.10, 0.25, 0.40) {
        foreach ($minEdge in 0.0, 0.02, 0.05) {
            $picked = @($group | Where-Object { $_.ask -le $cap -and ($_.fair - $_.ask - (Fee $_.ask)) -ge $minEdge })
            $pnl = 0.0
            foreach ($t in $picked) {
                $contracts = [math]::Floor($Stake / $t.ask)
                $payout = $(if ($t.won) { 1.0 } else { 0.0 })
                $pnl += $contracts * ($payout - $t.ask - (Fee $t.ask))
            }
            "  cap {0:N3} (>= {1,3:N0}x) minEdge {2:N2}: trades {3,3} wins {4,3} | P&L `${5,7:N2}" -f `
                $cap, (1 / $cap), $minEdge, $picked.Count, @($picked | Where-Object { $_.won }).Count, $pnl
        }
    }
    ""
}
