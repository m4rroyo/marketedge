# MarketEdge for Android

MarketEdge 1.0 is a native Android 8+ app. It talks directly to Kalshi from your phone, so it needs no server, no Codex and no Kalshi account. It only reads prices: you place trades in the Kalshi app.

## Weekly scanner

The automatic scanner only picks markets within 168 hours of trading close. Explore, market pages, the watchlist and AI research still show markets of any length. Crypto is excluded. Gas and weather run locally with their existing data sources. The optional private HTTPS feed in Settings imports passing signals from [the backend](../WEEKLY_FORECASTS.md). Local checks reprice each imported pick. The app never sends keys to this feed. Device-local Brier scores on the Scoreboard include untraded native scan forecasts. The server evaluates its own forecasts separately.

## Get the app

Every push builds a signed APK with GitHub Actions ([workflow](../.github/workflows/android.yml)):

- `main` builds go to the **latest-apk** release: `https://github.com/m4rroyo/marketedge/releases/tag/latest-apk`
- `claude/*` branch builds go to the **preview-apk** pre-release.

On your phone, open the release, tap `MarketEdge.apk`, and allow installs from your browser when Android asks.

The workflow keeps one signing key in the Actions cache so updates install over the old app. For a key that never changes, add two repository secrets: `MARKETEDGE_KEYSTORE_B64` (a base64-encoded `.jks`) and `MARKETEDGE_KEYSTORE_PASSWORD`.

## What's in it

- **Explore**: search, category tabs, and event cards with each outcome's chance as a percent.
- **Event** and **market** pages: market chance vs our model, a plain-English verdict, a trade planner that walks the order book with estimated fees, the official data behind econ markets, and the settlement rules.
- **Edges** (the scanner): samples open events within scan limits and ranks:
  - **Free money**: buying every NO (or every YES) in a mutually exclusive event for less than it must pay out.
  - **Model edges**: the GFS ensemble weather model for daily-high markets in seven cities.
  - **AI picks**: Claude researches a market on the web and gives its own odds. AI picks are paper-bet too, so the Scoreboard can compare AI vs no-AI.
  - **Likely wins**: 85–98.5¢ favorites that settle within your chosen window, ranked by return per day.
  - **Movers**: 10+ point moves in a day on real volume.
- **Watchlist** and **Settings**.

## API keys

Settings → API keys. Keys are encrypted with an Android Keystore key and stay on the phone. Each is optional:

| Key | Used for |
| --- | --- |
| Anthropic | AI research (Claude with web search). About 10–30¢ per lookup on your Anthropic bill. |
| FRED | Gas, CPI, unemployment, payrolls, Fed target, GDP and mortgage data on econ markets. |
| EIA | Weekly US retail gas price (preferred over FRED for gas). |
| BLS | CPI and unemployment when no FRED key is set. |

## Build it yourself

Install Android API 35, Build-Tools 35.0.0, a Java 21 JDK and `zip`, then:

```sh
export ANDROID_BUILD_TOOLS="$ANDROID_HOME/build-tools/35.0.0"
export ANDROID_PLATFORM_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
./android/build-apk.sh
```

The logic checks in `android/test/LogicTest.java` run on a plain JDK with the `org.json` jar; the workflow shows the command.

## Limits

- Fees use Kalshi's general taker formula (7% × price × (1 − price)), estimated on 100 contracts for preliminary screening and recalculated per fill level for verified model picks. Some series differ.
- "Free money" assumes you can fill every leg at the listed price. Check depth before buying.
- The weather model learns each city's recent forecast misses from Kalshi settlements, but only from days the app forecast the day before, so it needs about a week of scans before it adjusts anything. The AI can be wrong. Treat everything as a lead.
- The scoreboard won't call anything an edge until 10 bets of that kind have settled, and even then a win rate inside normal luck reads "No clear edge yet".

## Credits

Ideas (no code copied) borrowed from open-source projects:

- Scoreboard verdicts that measure edge against the price paid and refuse thin samples: [ryanfrigo/kalshi-ai-trading-bot](https://github.com/ryanfrigo/kalshi-ai-trading-bot) (MIT).
- Per-city weather bias correction from settled days: [AwpDemon/kalshi-weather-bot](https://github.com/AwpDemon/kalshi-weather-bot) (MIT) and [JHenzi/weatherbots](https://github.com/JHenzi/weatherbots).
- Skipping stale and off-quote prices on favorites: [damianabrol/kalshi-calibration-study](https://github.com/damianabrol/kalshi-calibration-study).
