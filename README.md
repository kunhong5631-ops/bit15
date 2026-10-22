# bit15

A Spring Boot bot that trades Kalshi's Bitcoin prediction markets: the **15-minute** (`KXBTC15M`) and **hourly** (`KXBTCD`) "will BTC be above X at close" contracts.

## Strategies

| Strategy                    | Profile       | Market | Idea                                                                                                                                                                                                                 |
| --------------------------- | ------------- | ------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `ApplyStrat` (yolo)         | `fifteen-min` | 15-min | Between `yoloWindowStartSecondsLeft` and `yoloWindowEndSecondsLeft` before close (default 80s → 15s), if BTC is still within `yoloPriceRange` of the baseline and one side pays more than `yoloMultiplier`x, buy that side. Uses the live WebSocket order book.                                                                        |
| `ApplyStrat2`               | `one-hour`    | Hourly | At the start of each hour, buys YES on the lowest strike priced at `targetPrice` (1¢) and NO on the highest strike priced at `targetPrice`, splitting `maxSpendPerHour` evenly between them, and holds both to settlement. |
| `ApplyStrat3` (early scalp) | `fifteen-min` | 15-min | In the first minutes of a market, buys whichever side drops to `buyThreshold` or below, then takes profit with a target that shrinks every minute, and force-sells before close. Uses the live WebSocket order book. |

`ApplyStrat` gets the BTC price through `BtcPriceHub`: BRTI ticks pushed by the local scraper to `ws://host:port/ws/btc-price` (or `POST /api/btc-price`) are primary; if none arrive for `btcPrice.brtiFreshSeconds`, it falls back to the median of live Coinbase, Kraken and Bitstamp trades. `ApplyStrat2` and `ApplyStrat3` only need Kalshi.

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

### Demo (paper money)

Use this to test strategies. It runs only `ApplyStrat3` against demo.kalshi.co:

```bash
docker compose --profile demo up -d --build bit15-demo
docker logs -f bit15-demo
docker compose --profile demo down
```

### Production

```bash
docker compose up -d --build   # bit15-15min on :8081, bit15-1hour on :8082
```

### Locally

Requires JDK 21.

```bash
./gradlew clean build
./gradlew bootRun --args="--spring.profiles.active=fifteen-min"        # production keys
./gradlew bootRun --args="--spring.profiles.active=fifteen-min,demo"   # demo keys
```

### Profiles

| Profile       | Effect                                                                                                                                    |
| ------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| `fifteen-min` | Runs `ApplyStrat` + `ApplyStrat3` on the 15-min markets                                                                                   |
| `one-hour`    | Runs `ApplyStrat2` on the hourly markets                                                                                                  |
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
| `strat.yoloWindowStartSecondsLeft`                          | Start buying once this many seconds remain until close (`80`)         |
| `strat.yoloWindowEndSecondsLeft`                            | Stop buying once fewer than this many seconds remain (`15`)           |
| `strat.yoloPriceRange`                                       | Only buy if BTC is within this many dollars of the baseline           |
| `strat.yoloMultiplier`                                       | Only buy if the payout multiplier is above this                       |
| `strat.yoloPriceToSpend`                                     | Dollars per yolo buy                                                  |
| `strat.slippageCents`                                        | Added to the ask when sizing an order (in `application.properties`)   |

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
│   └── FetchCrypto                            BTC price from Coinbase/Kraken/Bitstamp/CMC
├── util/      KalshiSigner (RSA-PSS request signing), PriceUtils
├── config/    WebClient beans
├── controller/BtcPriceController             POST /api/btc-price
└── model/     API request/response types
```
