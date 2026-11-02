<#
.SYNOPSIS
  Strat6 (favorite maker, container bit15-favorite) report since -Since: win/loss sizes, break-even, stop
  overshoot, if_held verdicts on exits, volatility and entry-price buckets, order flow and warnings.
.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .claude/skills/analyze-bot-logs/scripts/analyze-strat6.ps1 -Since "2026-10-31 09:26"
#>
param(
    [datetime]$Since = (Get-Date).AddDays(-1),
    [string]$LogRoot = "logs"
)
. "$PSScriptRoot/common.ps1"
$bot = "bit15-favorite"

$trades = @(Read-Trades $bot $LogRoot | Where-Object { $_.strategy -eq 'Strat6' -and $_.when -ge $Since })
$buys = @{}; foreach ($b in $trades | Where-Object action -eq 'buy') { $buys[$b.ticker] = $b }
$sells = @($trades | Where-Object action -eq 'sell')
$info = Get-MarketInfo $LogRoot

"=== Strat6 since $($Since.ToString('yyyy-MM-dd HH:mm')) ==="
if (-not $sells.Count) { "no closed trades"; return }
$rows = foreach ($s in $sells) {
    $b = $buys[$s.ticker]; $n = [double]$s.contracts
    $sigma = $null; if ($info.ContainsKey($s.ticker)) { $sigma = $info[$s.ticker].sigma }
    $fairAtStop = $null; if ($s.note -match 'fell to ([\d.]+)') { $fairAtStop = [double]$Matches[1] }
    [pscustomobject]@{
        ticker = $s.ticker; side = $s.side; entry = $(if ($b) { [double]$b.price } else { $null }); exit = [double]$s.price
        n = $n; pnl = [double]$s.pnl; fee = [double]$s.fee + $(if ($b) { [double]$b.fee } else { 0 })
        stop = $s.note -like 'stop*'; fairAtStop = $fairAtStop; sigma = $sigma
    }
}
$tp = @($rows | Where-Object { -not $_.stop }); $st = @($rows | Where-Object stop)
$avgTp = $(if ($tp.Count) { ($tp | ForEach-Object { $_.pnl / $_.n } | Measure-Object -Average).Average } else { 0 })
$avgSt = $(if ($st.Count) { ($st | ForEach-Object { $_.pnl / $_.n } | Measure-Object -Average).Average } else { 0 })
$stFee = $(if ($st.Count) { ($st | ForEach-Object { $_.fee / $_.n } | Measure-Object -Average).Average } else { 0 })
$pnl = ($rows | Measure-Object pnl -Sum).Sum; $fees = ($rows | Measure-Object fee -Sum).Sum
"trades {0} | take-profits {1} | stops {2} | win rate {3:P0}" -f $rows.Count, $tp.Count, $st.Count, ($tp.Count / $rows.Count)
"per contract: take-profit {0:+0.000;-0.000} | stop {1:+0.000;-0.000} (+ {2:N3} fee)" -f $avgTp, $avgSt, $stFee
if ($tp.Count -and $st.Count) {
    $loss = - $avgSt + $stFee
    "break-even win rate {0:P0} (loss/win = {1:N2}x)" -f ($loss / ($avgTp + $loss)), ($loss / $avgTp)
}
"P&L {0:+0.00;-0.00} | fees {1:N2} | net {2:+0.00;-0.00}" -f $pnl, $fees, ($pnl - $fees)

# Stop overshoot: how far past the stop line fair value was at trigger, and the sale vs fair
$ov = @($st | Where-Object { $_.fairAtStop -and $_.entry })
if ($ov.Count) {
    $stopDist = ($ov | ForEach-Object { $_.entry - $_.exit } | Measure-Object -Average).Average
    "stops: realized loss {0:N3}/contract on average | fair value at trigger {1:N3} below entry | sale {2:N3} below that fair value" -f `
        $stopDist, (($ov | ForEach-Object { $_.entry - $_.fairAtStop } | Measure-Object -Average).Average),
        (($ov | ForEach-Object { $_.fairAtStop - $_.exit } | Measure-Object -Average).Average)
}

# if_held rows (written by the ledger once each market settles)
$ih = @(Read-Trades $bot $LogRoot | Where-Object { $_.strategy -eq 'Strat6' -and $_.action -eq 'if_held' -and $_.when -ge $Since })
if ($ih.Count) {
    $ihS = @($ih | Where-Object { $_.note -like '*exit stop*' }); $ihT = @($ih | Where-Object { $_.note -like '*exit take profit*' })
    "if held: stops {0} (would have won {1}; holding instead {2:+0.00;-0.00}) | take-profits {3} (would have lost {4}; holding instead {5:+0.00;-0.00})" -f `
        $ihS.Count, @($ihS | Where-Object { $_.note -like '*held WON*' }).Count, ($ihS | ForEach-Object { [double]$_.pnl } | Measure-Object -Sum).Sum,
        $ihT.Count, @($ihT | Where-Object { $_.note -like '*held LOST*' }).Count, ($ihT | ForEach-Object { [double]$_.pnl } | Measure-Object -Sum).Sum
} else { "if held: no if_held rows in this period" }

""
"By BTC volatility at ~T-120 (from Strat1's calibration lines):"
foreach ($band in @(@(0, 3), @(3, 5), @(5, 8), @(8, 999))) {
    $g = @($rows | Where-Object { $_.sigma -ne $null -and $_.sigma -ge $band[0] -and $_.sigma -lt $band[1] })
    if ($g.Count) { "  {0}-{1} `$/s: trades {2,3} stops {3,3} ({4:P0}) net {5:+0.00;-0.00}" -f $band[0], $band[1], $g.Count, @($g | Where-Object stop).Count, (@($g | Where-Object stop).Count / $g.Count), (($g | Measure-Object pnl -Sum).Sum - ($g | Measure-Object fee -Sum).Sum) }
}
"By entry price:"
foreach ($band in @(@(0, 0.80), @(0.80, 0.85), @(0.85, 0.90), @(0.90, 1))) {
    $g = @($rows | Where-Object { $_.entry -ne $null -and $_.entry -ge $band[0] -and $_.entry -lt $band[1] })
    if ($g.Count) { "  {0:N2}-{1:N2}: trades {2,3} stops {3,3} ({4:P0}) net {5:+0.00;-0.00}" -f $band[0], $band[1], $g.Count, @($g | Where-Object stop).Count, (@($g | Where-Object stop).Count / $g.Count), (($g | Measure-Object pnl -Sum).Sum - ($g | Measure-Object fee -Sum).Sum) }
}
"Longest losing streak: " + $(
    $max = 0; $cur = 0
    foreach ($r in $rows) { if ($r.stop) { $cur++; if ($cur -gt $max) { $max = $cur } } else { $cur = 0 } }
    $max)

""
"Order flow and warnings (log):"
$log = @(Read-BotLog $bot $LogRoot | Where-Object { $t = Get-LogTime $_; $t -and $t -ge $Since })
$count = { param($p) @($log | Where-Object { $_ -like $p }).Count }
"  quotes {0} | fills {1} | post-only rejections {2} | filter blocks {3} | insufficient balance {4}" -f `
    (& $count '*Strat6*EDGE*'), (& $count '*Strat6*BOUGHT*'), (& $count '*post only cross*'), (& $count '*but not quoting*'), (& $count '*insufficient_balance*')
"  cancels not confirmed (tracked, not lost): buys {0} | exits {1} | never confirmed at roll: {2}" -f `
    (& $count '*maker buy*not confirmed canceled*'), (& $count '*maker exit*not confirmed canceled*'), (& $count '*never confirmed canceled*')
$cancels = $log | ForEach-Object { if ($_ -match 'canceled with no fill \((.+)\)\s*$') { ($Matches[1] -replace '[\d.\-]+', '#') -replace ' \(#\)$', '' } } | Group-Object | Sort-Object Count -Descending
if ($cancels) { "  cancel reasons: " + (($cancels | ForEach-Object { "$($_.Count) $($_.Name)" }) -join ' | ') }
$warn = $log | Where-Object { $_ -match ' (WARN|ERROR) ' -and $_ -notmatch 'not listed on Kalshi|failed to load KXBTC15M|reconnecting|not confirmed canceled|cancel of maker' } |
    ForEach-Object { ($_ -replace '^.*?(WARN|ERROR) 1 --- \[[^\]]*\] \S+\s*: ', '$1 ') -replace '\d+', '#' } | Group-Object | Sort-Object Count -Descending | Select-Object -First 8
if ($warn) { "  other warnings/errors:"; $warn | ForEach-Object { "    {0,4} {1}" -f $_.Count, $_.Name } } else { "  other warnings/errors: none" }
