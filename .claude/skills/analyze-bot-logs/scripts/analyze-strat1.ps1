<#
.SYNOPSIS
  Strat1 (yolo longshot, container bit15-strat1) report since -Since: every buy signal with its context and
  outcome, fills vs missed (no fill), P&L, and warnings. For the model-vs-market calibration tables run
  scripts/analyze-strat1-calibration.ps1 (repo root) as well.
.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .claude/skills/analyze-bot-logs/scripts/analyze-strat1.ps1 -Since "2026-10-31 09:26"
#>
param(
    [datetime]$Since = (Get-Date).AddDays(-1),
    [string]$LogRoot = "logs"
)
. "$PSScriptRoot/common.ps1"
$bot = "bit15-strat1"

$trades = @(Read-Trades $bot $LogRoot | Where-Object { $_.strategy -eq 'Strat1' -and $_.when -ge $Since })
$result = @{}
foreach ($t in Read-Trades $bot $LogRoot) { if ($t.note -match 'result (yes|no)') { $result[$t.ticker] = $Matches[1].ToUpper() } }
foreach ($k in ($info = Get-MarketInfo $LogRoot).Keys) { if ($info[$k].result -and -not $result.ContainsKey($k)) { $result[$k] = $info[$k].result } }

"=== Strat1 since $($Since.ToString('yyyy-MM-dd HH:mm')) ==="
$buys = @($trades | Where-Object action -eq 'buy'); $settles = @($trades | Where-Object action -eq 'settle'); $missed = @($trades | Where-Object action -eq 'missed')
$pnl = ($settles | ForEach-Object { [double]$_.pnl } | Measure-Object -Sum).Sum
$fees = ($trades | ForEach-Object { [double]$_.fee } | Measure-Object -Sum).Sum
"filled {0} (won {1}) | P&L {2:+0.00;-0.00} fees {3:N2} net {4:+0.00;-0.00}" -f $buys.Count, @($settles | Where-Object { [double]$_.pnl -gt 0 }).Count, $pnl, $fees, ($pnl - $fees)
"missed (no fill) {0} (would have won {1}) | if they had filled {2:+0.00;-0.00}" -f $missed.Count, @($missed | Where-Object { $_.note -like '*held WON*' }).Count, ($missed | ForEach-Object { [double]$_.pnl } | Measure-Object -Sum).Sum
if ($buys.Count) {
    "expected wins at the prices paid: {0:N2} (actual {1})" -f ($buys | ForEach-Object { [double]$_.price } | Measure-Object -Sum).Sum, @($settles | Where-Object { [double]$_.pnl -gt 0 }).Count
}

""
"Signals (from the log):"
$log = @(Read-BotLog $bot $LogRoot | Where-Object { $t = Get-LogTime $_; $t -and $t -ge $Since })
$filled = @{}; foreach ($l in $log) { if ($l -match 'BOUGHT (?:YES|NO) (\S+) x\d+ @ (\S+)') { $filled[$Matches[1]] = $Matches[2] } }
$seen = @{}
$sig = foreach ($l in $log) {
    if ($l -notmatch 'Yolo .{1,4} BUY (yes|no) \| delta: (\S+) \| trend (\S+) over \d+s .*\| ask: (\S+) \((\S+)x\) \| fair (\S+) \(edge (\S+)\)(.*)\| (KXBTC15M-\S+)') { continue }
    $m = $Matches.Clone() # later -match calls overwrite $Matches
    if ($seen.ContainsKey($m[9])) { continue }; $seen[$m[9]] = 1
    $sigma = $null; if ($m[8] -match 'sigma \$([\d.]+)/s') { $sigma = [double]$Matches[1] }
    [pscustomobject]@{
        when = (Get-LogTime $l).ToString('MM-dd HH:mm'); market = $m[9].Substring(9); side = $m[1]; dist = [double]$m[2]; trend = [double]$m[3]
        ask = [double]$m[4]; fair = [double]$m[6]; sigma = $sigma
        fill = $(if ($filled.ContainsKey($m[9])) { "@ $($filled[$m[9]])" } else { 'no fill' })
        result = $(if ($result.ContainsKey($m[9])) { if ($result[$m[9]] -eq $m[1].ToUpper()) { 'WON' } else { 'lost' } } else { '?' })
    }
}
if ($sig) { $sig | Format-Table when, market, side, ask, fair, dist, trend, sigma, fill, result -AutoSize | Out-String -Width 200 } else { "  none" }

$warn = $log | Where-Object { $_ -match ' (WARN|ERROR) ' -and $_ -notmatch 'not listed on Kalshi|failed to load KXBTC15M|reconnecting' } |
    ForEach-Object { ($_ -replace '^.*?(WARN|ERROR) 1 --- \[[^\]]*\] \S+\s*: ', '$1 ') -replace '\d+', '#' } | Group-Object | Sort-Object Count -Descending | Select-Object -First 8
if ($warn) { "warnings/errors:"; $warn | ForEach-Object { "  {0,4} {1}" -f $_.Count, $_.Name } } else { "warnings/errors: none" }
"calibration lines in period: CALIBRATE {0} | RESULT {1}" -f @($log | Where-Object { $_ -like '*Yolo CALIBRATE*' }).Count, @($log | Where-Object { $_ -like '*Yolo RESULT*' }).Count
