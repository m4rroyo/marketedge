# MarketEdge for Android

MarketEdge 0.3 is a native Android 8+ app. It uses Android views for market browsing, an opportunity review screen, watchlist, settings, and a trade calculator. The four tabs stay outside the screen's scrollable area. The native application connects directly to Kalshi's public HTTPS endpoints and does not use an embedded browser, OpenAI sign-in, or the MarketEdge server. It requires an internet connection to fetch live prices and depth.

Market lists use 40-contract cursor pages. Combination markets can be enabled in Settings. The watchlist, themes, and planning cash are stored on the device. These native settings use a separate storage format from prior web-based builds. The scanner shows markets with reviewable spreads on the current page, with PASS and an explicit explanation that independent forecast models are unavailable in this build. The standalone build does not include the web server's keyed FRED, BLS, or EIA integrations.

The calculator estimates hypothetical binary fills from the opposing order-book ladder. It uses the general taker fee estimate and does not place orders or reserve funds.

## Build the APK

Install Android API 35 and Android SDK Build-Tools 35.0.0, a Java 21 development kit, and the `zip` CLI. From the repository root run:

```sh
export ANDROID_BUILD_TOOLS="$ANDROID_HOME/build-tools/35.0.0"
export ANDROID_PLATFORM_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
./android/build-apk.sh
```

The build writes `android/build/MarketEdge.apk` and verifies its signature. It creates a local development signing key in the ignored build directory. Keep the same key for installed app updates. For distribution, provide a dedicated signing keystore via `MARKETEDGE_ANDROID_KEYSTORE`, `MARKETEDGE_ANDROID_STOREPASS`, and optionally `MARKETEDGE_ANDROID_KEY_ALIAS`. The optional `MARKETEDGE_ECJ_JAR` selects Eclipse's compiler when a Java runtime is available without javac.

Version 0.4 opens on Scanner. Each scan checks up to three pages, ranks markets by the YES bid–ask gap, and shows up to six candidates for manual review. Markets lists eight contracts per page with direct ticker lookup. Quote range graphics and a calculator slider show the spread and potential cash exposure.


Version 0.5 adds **Scanner → Run NYC weather forecast**. The app matches future NYC daily-high above/below contracts by their exact CLINYC rules, date, and strike. It counts GFS ensemble members from Open-Meteo that satisfy each rule after rounding forecast temperatures to whole Fahrenheit degrees. It displays YES and NO separately with the one-contract fee estimate, break-even probability, expected net value, and ±1°F sensitivity. The ensemble agreement is uncalibrated. The sensitivity range is a scenario check, and it does not measure statistical confidence or settlement-provider error. Same-day forecasts, other cities, and temperature bands are outside this implementation.

Version 0.6 adds event groups and category filters using Kalshi's open-event catalog. Categories reflect the event pages loaded so far. Native weather coverage now includes New York City, Chicago, Miami, Los Angeles, Austin, and Denver, including exact temperature ranges when the contract's date, station, rule, and strike agree. Open a supported contract to fetch its model directly. **Lean YES** or **Lean NO** requires a positive expected value after estimated fees in all three temperature scenarios. **Pass** covers missing evidence, pricing below break-even, and estimates that fail the sensitivity check. For other binary contracts, enter your own YES odds to compare fee-inclusive break-even and expected net returns for both sides.
