---
name: analyze-bot-logs
description: Analyze the bit15 Kalshi trading bots' logs, trades CSV and stats files (Strat6 in bit15-favorite, Strat1 in bit15-strat1), then report a summary and evidence-backed suggestions. Use when the user asks to look at, check or analyze their logs, trades, CSV, stats or strategy performance, asks why a strategy won or lost, or asks which parameters to change.
---

# Analyze bit15 bot logs

Produce a **summary + suggestions** for the strategies the user asks about (both if unspecified). Read the data first; suggest changes only where the numbers back them, and never change settings or deploy unless the user asks.

## Where the data is

| Bot (container) | Strategy | Files under `logs/<bot>/` |
|---|---|---|
| `bit15-favorite` | Strat6, favorite maker (buys 0.80–0.94 favorites as maker, +takeProfit maker exit, fair-value stop) | `bit15-favorite.log`, `-trades.csv`, `-stats.txt`, `archive/*.log.gz` |
| `bit15-strat1` | Strat1, yolo longshot (IOC buy of the cheap side, held to settlement) | same layout |
| `bit15-daily` | Strat7, daily tail ticket (1c on the daily 5pm BTC ladder at ~4pm ET, maker sell at entry x `strat7.takeProfitMultiplier` (10x), rest settles). Kalshi leg = strategy `Strat7` (YES by default); optional Polymarket US leg = `Strat7PM` (NO by default, tickers are slugs `cpc-btc-above-day-YYYY-MM-DD-<strike>`). Log lines `Strat7 [Kalshi] —` / `Strat7 [Polymarket US] —`. No script yet: read the CSV/stats; settings in `application-daily.properties` | same layout |

- **Always include `archive/*.log.gz`.** The log rolls over at midnight; the current file only holds today. The scripts already do this.
- **trades.csv** columns: `time,strategy,ticker,side,action,contracts,price,cash,fee,pnl,note`. Actions: `buy`, `sell`, `settle`, plus two what-if rows that never touch real P&L:
  - `if_held` (Strat6): written once a market it exited early settles. `pnl` = how much more holding to settlement would have made than the actual exit; note says `exit stop|take profit` and `held WON|LOST`.
  - `missed` (Strat1): a signal whose IOC order got no fill; `pnl` = what it would have made.
- **stats.txt**: all-time and today totals, plus `if held: …` and `missed (no fill): …` lines.
- **Strat1's calibration lines** (`Yolo CALIBRATE` / `Yolo RESULT`, one per market per checkpoint in `strat.calibrationSecondsLeft`) give every market's result and BTC volatility. A RESULT line needs all 60 final-minute BRTI ticks; when some are missing (~30% of markets on Nov 8) it is written later from Kalshi's settled result and reads `-> YES | Kalshi result (57/60 final-minute BRTI ticks received) | …`. **Logs before that fix (deployed after 2026-11-08) have no RESULT line for those markets**: rebuild them from the CALIBRATE lines plus Kalshi's result (`GET /trade-api/v2/markets/<ticker>`) rather than trusting RESULT counts. Strat6 analysis borrows them for "would holding have won" and volatility.
- **Settings**: `src/main/resources/application-fifteen-min.properties` (`strat.*` = Strat1, `strat6.*` = Strat6). Each settings change is a git commit; the startup line `ApplyStrat6 (favorite maker) LIVE | …` shows what Strat6 ran with. Use `git log --format="%h %ad %s" --date=format:"%m-%d %H:%M" -- src/main/resources/application-fifteen-min.properties` to find when settings changed, and analyze **since the last relevant change** (also show the previous period for comparison when useful).

## Steps

1. Find the period: the last settings change for that strategy (git log above, or the latest container start: `docker inspect <bot> --format "{{.Created}}"`), unless the user names one.
2. Run the scripts from the repo root (PowerShell 5; each reads archives and handles the open log file):
   ```
   powershell -NoProfile -ExecutionPolicy Bypass -File .claude/skills/analyze-bot-logs/scripts/analyze-strat6.ps1 -Since "YYYY-MM-DD HH:mm"
   powershell -NoProfile -ExecutionPolicy Bypass -File .claude/skills/analyze-bot-logs/scripts/analyze-strat1.ps1 -Since "YYYY-MM-DD HH:mm"
   powershell -NoProfile -ExecutionPolicy Bypass -File scripts/analyze-strat1-calibration.ps1
   ```
   The last one is the model-vs-market calibration for Strat1 (all data, per checkpoint).
3. Read `logs/<bot>/<bot>-stats.txt` and check `docker ps` (containers up, since when).
4. Dig into anything odd with targeted reads of the log (e.g. all lines for one ticker) before explaining it.
5. Write the report (format below).

## How to read the numbers

**Strat6**
- Judge by **win rate vs break-even win rate** (`loss / (win + loss)` per contract, including the stop's taker fee), not by win rate alone. Wins are capped near `takeProfit`; losses are bigger by design.
- **Stops always lose more than `stopLoss`**: fair value is checked per BTC tick and jumps past the line in fast moves, the stop sells at the bid (below fair value), and stops pay the taker fee. Expect ~5–8c more than the setting; the script shows the split.
- `if held` lines are the verdict on exits: stops that "would have won" are false stops (noise); take-profits that "would have lost" justify taking profit. Holding-instead totals that are clearly positive over **several days** argue for a wider stop / higher target; one trending day is not enough.
- "Cancels not confirmed (tracked, not lost)" is the fix for orphaned fills working. "never confirmed canceled at the roll" means check Kalshi for an untracked position.
- Strat6 keeps positions in memory: a container restart while it holds a position orphans it (missing from the ledger).

**Strat1**
- Payouts are lumpy (one win can be the whole P&L). Always state expected wins at the prices paid vs actual, and how many wins the conclusion rests on.
- `missed` rows show whether no-fills matter; if missed signals win, order pricing (IOC at exactly the ask) is costing money.
- Calibration: compare actual win rate with average ask (market) and average model fair, per ask bracket and checkpoint. A bracket is only interesting if it beats its price over dozens of snapshots, not a handful.

**Known harmless log noise** (don't report as problems): `not listed on Kalshi (not_found)` / `failed to load KXBTC15M-…` during Thursday ~03:00–05:00 ET (Kalshi lists no 15-minute markets); `reconnecting` right after container restarts or during that window; `post only cross` rejections (a maker quote that would have crossed during a fast move — protective); `cancel of maker buy … not_found` followed by tracking.

## Report format

1. **Headline**: one or two sentences — is each strategy making money in this period, and the single most important finding.
2. **Per strategy**: a small table (trades, win rate vs break-even, avg win/loss per contract, net after fees), then the 2–4 findings that explain it, each with its numbers (if_held verdicts, volatility/price buckets, streaks, order flow, anything unusual and what caused it).
3. **Suggestions**: only those the data supports, as a table `Setting | Now | Suggest | Why`, each with its sample size and main risk. If the data is too thin, say "keep the settings" and what would change your mind. It is fine to have no suggestions.
4. **Problems found** (bugs, errors, orphaned positions, ledger gaps), if any.

Be candid about small samples and single-day effects. Don't recommend reversing a change the user made just because a few trades went badly.

## Pitfalls (learned the hard way)

- PowerShell 5 `Set-Content`/`Out-File -Encoding utf8` add a BOM and mis-read the UTF-8 properties file (garbles `—`). Edit files with the Edit tool, never by rewriting them through PowerShell.
- In PowerShell, a nested `-match` overwrites `$Matches` — clone it first (`$m = $Matches.Clone()`). `if` is not an expression inside `( )`; use `$(if (…) {…} else {…})`.
- Log timestamps are 12-hour with AM/PM (`2026-10-30 09:13:27.867 PM`); don't cut the AM/PM off.
- Format signed numbers as `{0:+0.00;-0.00}`, not `{0:+0.00}` (that prints `-+0.30`).
- Docker bind mounts on Windows don't notify editors; an open CSV tab in the IDE can look stale while the file is fine.
