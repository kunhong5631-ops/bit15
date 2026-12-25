# Strat1 settings history

Moved unchanged from `application-fifteen-min.properties` on 2026-12-24. Settings named here that no longer exist were off, had no effect, or are now constants in `ApplyStrat.java`.

```properties
################Strat Properties (ApplyStrat yolo)###################
#Calibration (Oct 28-30, 186 markets at T-120 vs 277 at T-30): inside the final minute the model and the
#market agree and <2.5c longshots won 1/265, so there's no edge there. Two minutes out the model beat the
#market (~9:1 log score) and 4-25c sides with fair - ask - fee >= 0.02 won 3 of 12 (+$27.75 per $1 each),
#mostly $30-85 from the strike in fast markets. So: buy before the final minute, at 4x+ instead of 40x+.
#Few wins behind this; re-check with scripts/analyze-strat1-calibration.ps1 as data comes in.
#Only yolo while seconds-left-until-close is between these (200 -> 90 covers the T-180 and T-120 checkpoints;
#Nov 3 grid test: most cheap-side reversals were cheapest around T-180 and had recovered by T-120)
strat.yoloWindowStartSecondsLeft=200
strat.yoloWindowEndSecondsLeft=90
#Do not yolo on a BTC price older than this (feed died)
strat.maxPriceAgeSeconds=5
#Only buy if BRTI is within this many dollars of the strike (was 15: the winners at T-120 were $31-84 away)
#40 (was 20): at 20x, $20 blocked every trade from Nov 4 23:33 to Nov 8. Replay of 789 markets (Oct 28 - Nov 8,
#T-180/T-120): a <5c side was within $20 of the strike in only 2 snapshots; all 9 <5c winners were $31-148 away.
#Same replay with minEdge 0.05: <=$40 -> 0 markets, <=$60 -> 3, <=$80 -> 4, any distance -> 5 (all lost).
#40 again with the edge check off (Nov 10): replay of 1,144 markets (Oct 28 - Nov 10), any cheap side within the range:
#$30 -> 33 trades, 1 won, -$58 | $40 -> 73 trades, 5 won (market expected 3.1), +$243 | any distance -> 733, -$1,019.
#The $40 result rests on 3 wins $31-37 from the strike on Oct 31 - Nov 1 (one 1.2c win worth ~$250); 0 wins there since Nov 8
strat.yoloPriceRange=40
#...and the side pays more than this: 15x = ask below 6.67c (20x was below 5c; <5c sides won 1.2% vs 1.3c avg ask)
strat.yoloMultiplier=15
#...and only if the BRTI moved at least yoloMinTrend dollars toward that side over the last
#yoloTrendWindowSeconds (T-60 tick -> T-1 tick): rising for YES, falling for NO. -1000 = no trend requirement
strat.yoloTrendWindowSeconds=60
strat.yoloMinTrend=-1000
#...and only if fair value (TwapSettlementModel; uses the final-minute average once it starts)
#minus the ask and taker fee is at least minEdge. 0.02 at a 2c ask means fair >= ~4% (2x the price),
#leaving room for model error: the model priced every longshot 2-6x above the market on Oct 27.
#0.05 (was 0.02): in the Nov 3 grid test the higher edge filtered out the weakest early-window signals
#Candidate: 0.03 roughly doubles signals (Nov 8 replay at 20x, any distance: 0.05 -> 5 markets, 0.03 -> 11, 1 won).
#Unproven: 7 of the 9 <5c winners had a negative model edge, so the model isn't picking them out yet
#-1 = edge check OFF (Nov 10). Since Oct 28 the model's edge didn't pick winners: cheap sides with edge >= 0.05 won
#~5% vs the model's ~14% (1 of 19); 10 of the 11 20x reversals had edge <= 0 (sudden jumps the model rates ~0%).
#Any negative value turns it off; the IOC limit is then ask + maxChaseCents (capped at the multiplier's price).
#Test: buy any 15x side within $40 and see whether wins beat the ~1 in 35 the asks imply
strat.minEdge=-1
strat.takerFeeRate=0.07
#...and only in extreme markets: BTC volatility (the model's sigma, $ per second) at least this. 0 = off.
#(5.5 is about the top quarter of markets; median ~3.5)
strat.minSigmaPerSecond=0
#Fair value volatility: one-second BRTI returns over the last volWindowSeconds (same as Strat4)
strat.volWindowSeconds=300
strat.minVolReturns=120
#1.0, not inflated: extra vol directly inflates the longshot odds Strat1 buys
strat.volMultiplier=1.0
#Every market logs "Yolo CALIBRATE" (fair value vs asks) at each of these seconds-left checkpoints and one
#"Yolo RESULT" per checkpoint after close, traded or not, to check the model's odds against what settles.
#180 and 120 = inside the 200 -> 90 buy window, 30 = inside the final minute.
#Analyze with scripts/analyze-strat1-calibration.ps1
#Candidate: add 300 to collect data on whether an earlier window start finds more 20x signals (logging only)
strat.calibrationSecondsLeft=180,120,30
strat.yoloPriceToSpend=3
#Added to the ask when sizing a yolo buy (contracts = yoloPriceToSpend / (ask + slippageCents))
strat.slippageCents=0.01
#Fills: 14 of the first 26 signals got no fill — a signal fires the moment the ask first drops under
#1/yoloMultiplier, usually a small last offer others take within the ~250ms the order needs.
#The IOC limit may go up to maxChaseCents above the ask (even past 1/yoloMultiplier), still only while
#fair - price - fee >= minEdge; and a no-fill is retried up to maxAttemptsPerMarket times, retryDelayMs apart,
#while the signal still passes. Only the last failed attempt is booked as "missed".
strat.maxChaseCents=0.01
strat.maxAttemptsPerMarket=3
strat.retryDelayMs=1000
```
