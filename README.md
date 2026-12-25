# bit15

A Spring Boot bot that trades Kalshi's Bitcoin prediction markets: the **15-minute** (`KXBTC15M`) and **hourly** (`KXBTCD`) "will BTC be above X at close" contracts.

## Strategies

| Strategy                    | Profile       | Market | Idea                                                                                                                                                                                                                 |
| --------------------------- | ------------- | ------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `ApplyStrat` (yolo)         | `fifteen-min` | 15-min | Between `yoloWindowStartSecondsLeft` and `yoloWindowEndSecondsLeft` before close (default 200s → 90s), if the official BRTI is within `yoloPriceRange` of the strike and one side pays more than `yoloMultiplier`x, buy it immediately and hold to settlement. Uses the live WebSocket order book and Kalshi's BRTI feed. |
| `ApplyStrat2`               | `one-hour`    | Hourly | At the start of each hour, buys YES on the lowest strike priced at `targetPrice` (1¢) and NO on the highest strike priced at `targetPrice`, splitting `maxSpendPerHour` evenly between them, and holds both to settlement. |
| `ApplyStrat3` (early scalp) | `fifteen-min` | 15-min | In the first minutes of a market, buys whichever side drops to `buyThreshold` or below, then takes profit with a target that shrinks every minute, and force-sells before close. Uses the live WebSocket order book. |
| `ApplyStrat6` (favorite maker) | `fifteen-min` | 15-min | Between `entryStartSecondsLeft` and `entryStopSecondsLeft` (default 720s → 180s), finds the favorite (ask between `minPrice` and `maxPrice`, 70¢–92¢). If BRTI fair value beats our bid by `minEdge` after the maker fee (YES needs `yesExtraEdge` more), rests a post-only buy 1¢ above the best bid. Then rests a post-only sell at entry + `takeProfit`, stops out if fair value falls `stopLoss` below entry, and otherwise holds to settlement. Makers lose far less than takers on Kalshi, favorites are slightly underpriced, and YES is overbet. Dry run by default. |

| `ApplyStrat7` (daily tail ticket) | `daily` | Daily | At `entryTime` (00:00 ET, the midnight before the 5pm close; the ladder is listed at 4pm the day before) for `entryWindowMinutes`, buys the first strike whose side costs at most `targetPrice` (1¢) with up to `maxSpendPerDay`: on **Kalshi** always (`KXBTCD-…17`, `kalshi.side`, YES by default), and also on **Polymarket US** when `polymarket.enabled=true` (`btc-above-day-…`, `polymarket.side`, NO by default). Then rests a post-only sell at `takeProfitMultiplier` x entry (10x: 1¢ → 10¢); when it fills it's out of the event, and anything unsold by the close settles. No new daily ladder closes on a Friday, so it sits Thursdays out. Dry run by default. |

`ApplyStrat`, `ApplyStrat4`, `ApplyStrat5` and `ApplyStrat6` read the official BRTI from Kalshi's WebSocket (`BrtiIndexStream`). `ApplyStrat2` and `ApplyStrat3` only need Kalshi's order book.

## Setup

### 1. Kalshi API keys

Create an API key in your Kalshi account (and a separate one at [demo.kalshi.co](https://demo.kalshi.co) for paper trading). Save the private key `.pem` files outside the repo, e.g.:

```
C:\Users\<you>\.credentials\kalshi-private-key.pem        # production
C:\Users\<you>\.credentials\kalshi-demo-private-key.pem   # demo
```

### 2. `.env`

Create a `.env` file in the project root. It is gitignored, so never commit it.

```properties
# Folder with the .pem files; Docker mounts it read-only at /app/keys
KAL_CREDENTIALS_DIR=C:/Users/<you>/.credentials

# Production
KAL_API_KEY=<key id>
KAL_PRIVATE_KEY_PATH=C:/Users/<you>/.credentials/kalshi-private-key.pem

# Demo
KAL_DEMO_API_KEY=<demo key id>
KAL_DEMO_PRIVATE_KEY_PATH1=C:/Users/<you>/.credentials/kalshi-demo-private-key.pem

```

Docker Compose reads `.env` automatically. Spring Boot does **not**, so for local runs load these as environment variables. In IntelliJ, add them to the run configuration:

<img width="461" height="162" alt="IntelliJ environment variables" src="https://github.com/user-attachments/assets/71475530-8e9c-4df2-a57d-f3ee0d51b9dc" />

## Running

### Docker

Every container belongs to a Compose profile, so nothing starts unless you name one. Run commands from the project root, and add `--build` after code changes.

| Compose profile | Starts                                                         | Money |
| --------------- | -------------------------------------------------------------- | ----- |
| `prod-strat1`   | `bit15-strat1` (Strat1 only) and `bit15-recorder`               | Dry run until `STRAT1_DRYRUN: "false"` (the recorder never trades) |
| `recorder`      | `bit15-recorder` only: records every 15-min market, see [Market recordings](#market-recordings) | None  |
| `prod-strat2`   | `bit15-1hour` (Strat2)                                         | Real  |
| `prod-strat3`   | `bit15-strat3` (Strat3 only)                                   | Real  |
| `prod-twap`     | `bit15-twap` (Strat4)                                          | Real  |
| `prod-fade`     | `bit15-fade` (Strat5)                                          | Real  |
| `prod-favorite` | `bit15-favorite` (Strat6)                                      | Dry run until `STRAT6_DRYRUN: "false"` |
| `demo-15min`    | `bit15-demo`, `bit15-demo-yolo`, `bit15-demo-twap`, `bit15-demo-fade`, `bit15-demo-favorite` | Paper |
| `demo-1hour`    | `bit15-demo-1hour`                                             | Paper |

> Each prod container runs exactly one strategy, so the prod profiles can be combined freely. `bit15-twap` and `bit15-fade` have dry run turned off and place real orders.
>
> Strat1/4/5/6 read BRTI directly from Kalshi's WebSocket.

#### Start

```bash
# Demo (paper money)
docker compose --profile demo-15min up -d --build                   # all 15-min demo containers
docker compose --profile demo-1hour up -d --build
docker compose --profile demo-15min up -d --build bit15-demo-twap   # just one container

# Production (real money, except prod-strat1 while STRAT1_DRYRUN is "true")
docker compose --profile prod-strat1 --profile prod-strat2 up -d --build
docker compose --profile prod-strat3 up -d --build
docker compose --profile prod-twap up -d --build
docker compose --profile prod-fade up -d --build
docker compose --profile prod-twap --profile prod-fade up -d --build   # both
```

#### Logs

```bash
docker ps                                   # what's running + ports
docker compose logs -f bit15-twap           # follow one container
docker compose --profile demo-15min logs -f # follow a whole profile
docker logs --tail 200 bit15-fade           # last 200 lines
```

#### Log files, trades and stats

Every container writes to its own folder, `./logs/<container>/` on the host (named by `BOT_NAME`). The files are kept when a container is rebuilt:

| File                        | Contents                                                                                     |
| --------------------------- | -------------------------------------------------------------------------------------------- |
| `<container>.log`           | Full console log. Rolls at 20MB and daily into `archive/` (gzipped), keeps 30 days.          |
| `<container>-trades.csv`    | One row per buy, sell and settlement: `time,strategy,ticker,side,action,contracts,price,cash,fee,pnl,note` |
| `<container>-stats.txt`     | Totals per strategy, all-time and today (ET): buys, contracts, bought/sold/settled value, P&L, fees, net, win rate |

Stats are rebuilt from the CSV on startup. A position held to settlement is booked at $1 or $0 once Kalshi publishes the market result, usually within a minute of close. Dry-run trades are tracked as `Strat4 (dry run)` / `Strat5 (dry run)`, apart from real money.

```bash
cat logs/bit15-twap/bit15-twap-stats.txt
tail -f logs/bit15-fade/bit15-fade.log
ls logs/bit15-fade/archive/
```

#### Redeploy one container

```bash
docker compose --profile prod-strat1 up -d --build bit15-strat1   # rebuilds only bit15-strat1
```

#### Stop

```bash
docker compose --profile demo-15min down    # stop + remove a whole profile
docker compose stop bit15-demo-yolo         # stop one, keep the container
docker compose rm -sf bit15-demo-yolo       # stop + remove one
```

Always pass `--profile` to `down`. Without it, Compose doesn't see the services in that profile and leaves them running.

#### Ports

| Container      | Port | Container          | Port |
| -------------- | ---- | ------------------ | ---- |
| `bit15-strat1`  | 8081 | `bit15-demo`       | 8083 |
| `bit15-1hour`  | 8082 | `bit15-demo-1hour` | 8084 |
| `bit15-twap`   | 8088 | `bit15-demo-yolo`  | 8085 |
| `bit15-fade`   | 8089 | `bit15-demo-twap`  | 8086 |
| `bit15-strat3` | 8090 | `bit15-demo-fade`  | 8087 |
| `bit15-favorite` | 8091 | `bit15-demo-favorite` | 8092 |

### Locally

Requires JDK 21.

```bash
./gradlew clean build
./gradlew bootRun --args="--spring.profiles.active=fifteen-min"        # production keys
./gradlew bootRun --args="--spring.profiles.active=fifteen-min,demo"   # demo keys
```

### Spring profiles

| Profile       | Effect                                                                                                                                    |
| ------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| `fifteen-min` | Runs `ApplyStrat` + `ApplyStrat3` on the 15-min markets                                                                                   |
| `one-hour`    | Runs `ApplyStrat2` on the hourly markets                                                                                                  |
| `daily`       | Runs `ApplyStrat7` on the daily (5pm ET) BTC ladder: Kalshi, plus Polymarket US if enabled                                              |
| `demo`        | Combine with the above. Points every Kalshi call at demo, uses the `KAL_DEMO_*` keys, turns `ApplyStrat` off, and logs order-book updates |

## Configuration

Settings live in `src/main/resources/application-<profile>.properties`. Prices are in dollars (`0.30` = 30¢).

### ApplyStrat3 — `application-fifteen-min.properties`

| Property                                                                  | Meaning                                                                              |
| ------------------------------------------------------------------------- | ------------------------------------------------------------------------------------ |
| `strat3.enabled`                                                          | Turn the strategy on/off                                                             |
| `strat3.entryWindowStartMinutesLeft` / `strat3.entryWindowEndMinutesLeft` | Only buy while minutes-to-close is between these (`15` → `12` = first 3 minutes)     |
| `strat3.buyThreshold`                                                     | Buy a side once its ask is at or below this                                          |
| `strat3.takeProfit`                                                       | Profit per contract required right after buying                                      |
| `strat3.takeProfitDecayPerMinute`                                         | Required profit drops by this much per minute held                                   |
| `strat3.minTakeProfit`                                                    | Required profit never goes below this                                                |
| `strat3.forceExitMinutesLeft`                                             | At this many minutes to close, sell everything into the current bids, profit or loss |
| `strat3.dollarsToSpend`                                                   | Dollars per entry (`contracts = floor(dollarsToSpend / ask)`)                        |
| `fifteenMin.marketRefreshMs`                                              | How often to check for the next market (shared)                              |

Example with `takeProfit=0.10`, `takeProfitDecayPerMinute=0.01`, `minTakeProfit=0.01`, bought at 0.30: sell at ≥0.40 right away, ≥0.37 after 3 minutes, ≥0.31 after 9+ minutes, and force-sell at `forceExitMinutesLeft`.

### ApplyStrat (yolo) — `application-fifteen-min.properties`

| Property                                                     | Meaning                                                               |
| ------------------------------------------------------------ | --------------------------------------------------------------------- |
| `strat1.enabled`                                             | Turn the strategy on/off (default `true`)                             |
| `strat1.dryRun`                                              | `true` = paper trading, no orders; `false` = real money. `docker-compose.yml` sets it with `STRAT1_DRYRUN`, now `"true"` for `bit15-strat1` |
| `strat.yoloWindowStartSecondsLeft`                           | Start buying once this many seconds remain until close (`200`)        |
| `strat.yoloWindowEndSecondsLeft`                             | Stop buying once fewer than this many seconds remain (`90`)           |
| `strat.yoloPriceRange`                                       | Only buy if BRTI is within this many dollars of the strike (`40`)     |
| `strat.yoloMultiplier`                                       | Only buy if the payout multiplier is above this (`15`)                |
| `strat.minEdge`                                              | Only buy if fair value - ask - taker fee is at least this; negative = off (`-1`) |
| `strat.yoloPriceToSpend`                                     | Most dollars per market (immediate-or-cancel, held to settlement)     |
| `strat.maxChaseDollars`                                      | How far above the ask the order may pay (`0.01` = 1c)                 |
| `strat.maxAttemptsPerMarket`                                 | Tries per market when an order gets no fill (`3`)                     |

### BTC price stream — `application.properties`

| Property                     | Meaning                                                                     |
| ---------------------------- | --------------------------------------------------------------------------- |
| `btcPrice.stream.enabled`    | Stream the BTC price from exchanges (only connects if a strategy needs it) |
| `btcPrice.publishIntervalMs` | How often the median is pushed to strategies (only when it changed)        |
| `btcPrice.maxAgeSeconds`     | Ignore an exchange whose last trade is older than this                     |

### ApplyStrat2 — `application-one-hour.properties`

| Property                         | Meaning                                                                                      |
| -------------------------------- | -------------------------------------------------------------------------------------------- |
| `strat.hourly.targetPrice`       | Buy the first YES (lowest strike) and first NO (highest strike) whose ask is at or below this |
| `strat.hourly.maxSpendPerHour`   | Maximum dollars per hour, split evenly between YES and NO (`contracts per side = maxSpendPerHour / 2 / targetPrice`) |
| `strat.hourly.entryWindowMinutes`| Only buy within this many minutes after the hour opens                                       |
| `strat.hourly.scanMs`            | How often to check the hourly markets                                                        |

### ApplyStrat7 — `application-daily.properties`

| Property                    | Meaning                                                                                          |
| --------------------------- | ------------------------------------------------------------------------------------------------ |
| `strat7.enabled`            | Turn the strategy on/off                                                                         |
| `strat7.dryRun`             | Kalshi leg: `true` logs and books what it would buy (at the ask, up to its size) without placing orders |
| `strat7.kalshi.side`        | Side bought on Kalshi: `yes` = lowest strike whose YES ask ≤ `targetPrice`, `no` = highest strike whose NO ask ≤ `targetPrice` |
| `strat7.polymarket.enabled` | `true` also trades Polymarket US's daily ladder as a separate leg (ledger name `Strat7PM`); `false` = Kalshi only |
| `strat7.polymarket.side`    | Side bought on Polymarket US (`no` by default; NO ask = 1 - YES bid)                              |
| `strat7.polymarket.dryRun`  | Dry run for the Polymarket US leg on its own; live needs `POLYMARKET_KEY_ID` / `POLYMARKET_SECRET_KEY` |
| `strat7.targetPrice`        | Buy the first strike whose side's ask is at or below this (both venues)                         |
| `strat7.maxSpendPerDay`     | Maximum dollars per daily ladder, per venue (`contracts = maxSpendPerDay / targetPrice`)         |
| `strat7.entryTime`          | When to buy, ET 24h clock (`00:00` = midnight before the 5pm close; from `16:00` = the evening before). Not at the 4pm listing: Kalshi's strikes carry ~80¢ opening asks for ~20 min, so only the top strike shows 1¢. By midnight the first 1¢ YES is ~$2,000–2,500 above BTC |
| `strat7.entryWindowMinutes` | ...then buy for this many minutes (`5`)                                                            |
| `strat7.takeProfitMultiplier` | Once buying ends, rest a post-only sell of everything at entry x this (`10`: 1¢ → 10¢, rounded up to a cent, max 99¢); unsold contracts settle. `0` = hold to settlement |
| `strat7.exitPollMs`         | How often to check the take-profit sell                                                          |
| `strat7.scanMs`             | How often to check the daily ladder                                                              |
| `polymarket.us.keyId` / `polymarket.us.secretKey` | API key from polymarket.us/developer (env `POLYMARKET_KEY_ID` / `POLYMARKET_SECRET_KEY`, in `application.properties`); only needed to trade live |

## Market recordings

`bit15-recorder` saves every 15-minute market, reversal or not, in `logs/bit15-recorder/`. It runs no strategy and is a separate container, so it can't affect trades. Restarts and rebuilds keep the files. **Open a copy in Excel, not the file itself**: Excel locks it (rows then wait in memory until you close it).

**`markets.csv`** has one row per market, added about a minute after it closes. `source` is `live_brti` (recorded by the bot) or `past_binance` (past markets, filled in on 2026-12-24).

| Column | Meaning |
| ------ | ------- |
| `close_utc`, `close_new_york` | When the market closed |
| `strike`, `final_price`, `result` | Kalshi's strike, settlement price and winning side |

The rest repeats for 180, 120 and 60 seconds left (`distance_180s`, `distance_120s`, ...) and holds only what was known at that moment. Blank = not known.

| Column | Meaning |
| ------ | ------- |
| `btc` | Bitcoin price: BRTI (live) or Binance BTC/USDT (past) |
| `distance` | Dollars above (+) or below (-) the strike. For past rows, measured against Binance's own average at the strike time, because Binance and BRTI differ by some dollars; so there it is not `btc - strike` |
| `leader` | The side Bitcoin was on: `yes` at or above the strike, `no` below |
| `reversed` | **1 = the leader at that moment lost**, 0 = it won |
| `volatility` | Bitcoin's typical one-minute move in dollars (last 5, 15 and 60 minutes combined). Binance and BRTI may not jitter alike, so check that live and past values line up before mixing them. Live: blank for the first ~50 minutes after a restart |
| `quietness` | ln(last 24 hours' volatility / recent volatility); above 0 = quieter than the day. Live: blank for the first ~20 hours after a restart |
| `move_1m` | Dollars Bitcoin moved in the last minute |
| `volume_1m` | BTC traded in the last minute: Coinbase (live) or Binance (past). Not comparable between the two |
| `volume_ratio` | `volume_1m` over the last hour's average minute. Use this one across live and past rows |
| `yes_bid`, `yes_ask`, `no_bid`, `no_ask` | Kalshi's best prices in dollars; the ask is what a buy costs |

**`days/<day>.csv`** has one row per second for a New York day (times are UTC): BRTI, Kalshi's best prices and sizes, the running final-minute average and Coinbase's trades. It is about 11 MB while the day runs.

### Midnight archive

Each night at 12:00 AM New York time the recorder waits for the 11:45 PM market's result (usually a minute or two, at most 6 hours), then summarizes the day and replaces its file with `days/<day>.csv.gz`, about 2.3 MB a day or 0.9 GB a year. The original is deleted only after the compressed copy was read back and matches it. Days missed while the PC was off are archived at the next start. No data is thrown away; `pandas.read_csv` opens the `.gz` directly.

**`daily.csv`** gets one row per day:

| Column | Meaning |
| ------ | ------- |
| `markets`, `with_result` | Markets recorded, and how many have a result |
| `reversal_rate_180s` / `_120s` / `_60s` | Share of markets where the side ahead at that moment lost |
| `cheap_bets_...`, `cheap_wins_...`, `cheap_avg_ask_...` | Sides asking 10¢ or less at 180 / 120 seconds left, how many won, and their average price. Wins / bets above the average price (plus fees) = cheap sides paid off that day |
| `btc_open`, `btc_high`, `btc_low`, `btc_close`, `volume` | Bitcoin over the day (BRTI), and BTC traded on Coinbase |
| `seconds_recorded` | 86,400 = nothing missed |

**`market_paths.csv`** gets one row per market. It describes the whole market, so use it to study what happened, **not as an input to an equation**: most of it isn't known when you would bet.

| Column | Meaning |
| ------ | ------- |
| `crossings`, `last_cross_seconds_left` | How often Bitcoin crossed the strike, and when it last did |
| `max_above`, `max_below` | Furthest it got above and below the strike, in dollars |
| `yes_low_ask_5m`, `no_low_ask_5m` (and `..._seconds_left`) | The cheapest each side was offered in the last 5 minutes, and when |
| `volume`, `seconds_recorded` | BTC traded on Coinbase during the market, and seconds recorded (900 = all) |

`pending.json` holds markets waiting for Kalshi's result; leave it alone.

## Project layout

```
src/main/java/com/
├── service/
│   ├── ApplyStrat, ApplyStrat2, ApplyStrat3   strategies
│   ├── KalshiService                          Kalshi REST client (events, markets, orders)
│   ├── KalshiOrderBookStream                  live order books over Kalshi's WebSocket
│   ├── BtcPriceStream                         live BTC price (median of Coinbase/Kraken/Bitstamp WebSockets)
│   ├── FifteenMinMarketTracker                tracks the open 15-min market + its order-book subscription
│   ├── OrderExecutor                          places orders ("buy 10 NO @ 0.30" → Kalshi V2 format)
│   └── FetchCrypto                            BTC price from Coinbase/Kraken/Bitstamp
├── util/      KalshiSigner (RSA-PSS request signing), PriceUtils
├── config/    WebClient beans
├── controller/BtcPriceController             POST /api/btc-price
└── model/     API request/response types
```
