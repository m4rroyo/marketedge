package com.marketedge.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;

/** Plain-JVM checks for the money math. Run by .github/workflows/android.yml. */
public final class LogicTest {
    private static int failures;

    public static void main(String[] args) throws Exception {
        check(!Scanner.tradable(market("KXBTC-TEST", "0.60", "0.41", "3600")), "Crypto excluded");
        check(!Scanner.tradable(market("X", "0.60", "0.41", "604801")), "Weekly cap");
        check(Scanner.viewable(market("X", "0.60", "0.41", "1209600")), "Two-week market still browsable");
        check(!Scanner.viewable(market("KXBTC-TEST", "0.60", "0.41", "1209600")), "Crypto never browsable");
        ClaudeResearch.Result longAi = new ClaudeResearch.Result();
        longAi.probabilityYes = 0.80;
        Scanner.Opportunity longPick = Scanner.fromResearch(market("LONG-A", "0.60", "0.41", "1209600"), longAi);
        check(longPick != null && longPick.badge.startsWith("Lean YES"), "AI pick on a two-week market says Lean YES");
        check(!Scanner.tradable(market("X", "0.60", "0.41", "-1")), "Expired market");
        check(!Scanner.tradable(market("X", "0.60", "0.41", "3600").put("category", "Crypto")), "Category exclusion");
        JSONObject regular = market("KXAAAGASW-TEST", "0.50", "0.51", "86400")
                .put("rules_primary", "If average regular gas prices for United States are strictly greater than $3.3700 on Dec 21, 2026 according to AAA, then the market resolves to Yes.")
                .put("strike_type", "greater").put("floor_strike", 3.37);
        EconModel.Gas current = new EconModel.Gas();
        current.asOf = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        current.latest = 3.38;
        check(EconModel.stress(current, regular, true) < EconModel.chance(current, regular),
                "AAA US contract uses adverse basis stress");
        check(!Scanner.tradable(market("KXAAAGASW-TEST", "0.50", "0.51", "86400").put("close_time", "bad")),
                "Unparseable deadline rejected");
        bundleNoLocksProfit();
        paperBookGrades();
        gasModelPrices();
        bundleSkipsFairPrices();
        bundleYesNeedsCoverage();
        nearSureRanksBySettlement();
        moverNeedsVolume();
        feesMatchKalshiFormula();
        parsesClaudeJson();
        aiPickNeedsEdge();
        weatherIsCalibrated();
        scoreboardIsHonest();
        nearSureSkipsStalePrices();
        weatherLearnsCityBias();
        weatherLongShotsWaitForData();
        favoritesNeedASecondOpinion();
        if (failures > 0) {
            System.out.println(failures + " check(s) failed");
            System.exit(1);
        }
        System.out.println("All logic checks passed");
    }

    private static void check(boolean ok, String name) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    private static JSONObject market(String ticker, String yesAsk, String noAsk, String closeIn) throws Exception {
        return new JSONObject().put("ticker", ticker).put("status", "active").put("market_type", "binary")
                .put("yes_ask_dollars", yesAsk).put("no_ask_dollars", noAsk)
                .put("yes_bid_dollars", new BigDecimal(yesAsk).subtract(new BigDecimal("0.01")).toPlainString())
                .put("volume", 5000).put("volume_24h", 2000)
                .put("close_time", Instant.now().plusSeconds(Long.parseLong(closeIn)).toString())
                .put("yes_sub_title", ticker);
    }

    @SuppressWarnings("unchecked")
    private static List<Scanner.Opportunity> run(String method, Object... args) throws Exception {
        List<Scanner.Opportunity> out = new ArrayList<>();
        Object[] full = new Object[args.length + 1];
        System.arraycopy(args, 0, full, 0, args.length);
        full[args.length] = out;
        for (Method m : Scanner.class.getDeclaredMethods()) {
            if (m.getName().equals(method)) {
                m.setAccessible(true);
                m.invoke(null, full);
            }
        }
        return out;
    }

    private static void bundleNoLocksProfit() throws Exception {
        // Three exclusive outcomes, NO asks 0.60 + 0.62 + 0.70 = 1.92 < payout of 2.
        JSONArray markets = new JSONArray()
                .put(market("A", "0.41", "0.60", "86400"))
                .put(market("B", "0.39", "0.62", "86400"))
                .put(market("C", "0.31", "0.70", "86400"));
        JSONObject event = new JSONObject().put("event_ticker", "EV").put("title", "Who wins?")
                .put("mutually_exclusive", true).put("markets", markets);
        List<Scanner.Opportunity> found = run("bundles", event, markets);
        Scanner.Opportunity lock = found.stream().filter(o -> o.badge.endsWith("locked")).findFirst().orElse(null);
        check(lock != null && lock.profitPerContract > 0.025 && lock.profitPerContract < 0.04,
                "NO bundle finds ~3¢ locked profit after fees (8¢ gap minus ~5¢ fees) (" + (lock == null ? "none" : lock.profitPerContract) + ")");
    }

    private static void bundleSkipsFairPrices() throws Exception {
        JSONArray markets = new JSONArray()
                .put(market("A", "0.51", "0.50", "86400"))
                .put(market("B", "0.51", "0.50", "86400"));
        JSONObject event = new JSONObject().put("event_ticker", "EV").put("mutually_exclusive", true).put("markets", markets);
        check(run("bundles", event, markets).isEmpty(), "No bundle when prices add up past $1");
        JSONObject loose = new JSONObject().put("event_ticker", "EV").put("mutually_exclusive", false).put("markets", markets);
        check(run("bundles", loose, markets).isEmpty(), "No bundle for non-exclusive events");
    }

    private static void bundleYesNeedsCoverage() throws Exception {
        JSONArray markets = new JSONArray()
                .put(market("A", "0.45", "0.56", "86400"))
                .put(market("B", "0.45", "0.56", "86400"));
        JSONObject event = new JSONObject().put("event_ticker", "EV").put("mutually_exclusive", true).put("markets", markets);
        List<Scanner.Opportunity> found = run("bundles", event, markets);
        check(found.size() == 1 && found.get(0).confidence.contains("must happen"),
                "Cheap YES bundle is flagged as needing full coverage");
    }

    private static void nearSureRanksBySettlement() throws Exception {
        JSONObject event = new JSONObject().put("event_ticker", "EV").put("title", "Thing").put("category", "Economics");
        List<Scanner.Opportunity> soon = run("nearSure", event, market("S", "0.95", "0.06", "86400"), Instant.now(), 14);
        List<Scanner.Opportunity> later = run("nearSure", event, market("L", "0.95", "0.06", "518400"), Instant.now(), 14);
        check(soon.size() == 1 && later.size() == 1 && soon.get(0).score > later.get(0).score,
                "Same 95¢ favorite ranks higher when it settles sooner");
        List<Scanner.Opportunity> far = run("nearSure", event, market("F", "0.95", "0.06", "3000000"), Instant.now(), 14);
        check(far.isEmpty(), "Ignores favorites outside the day window");
        List<Scanner.Opportunity> coin = run("nearSure", event, market("C", "0.55", "0.46", "86400"), Instant.now(), 14);
        check(coin.isEmpty(), "Ignores coin flips");
    }

    private static void moverNeedsVolume() throws Exception {
        JSONObject event = new JSONObject().put("event_ticker", "EV").put("title", "Thing");
        JSONObject jumped = market("M", "0.70", "0.31", "86400").put("last_price_dollars", "0.70").put("previous_price_dollars", "0.45");
        check(run("mover", event, jumped).size() == 1, "Flags a 25-point jump with volume");
        JSONObject thin = market("T", "0.70", "0.31", "86400").put("last_price_dollars", "0.70")
                .put("previous_price_dollars", "0.45").put("volume_24h", 20);
        check(run("mover", event, thin).isEmpty(), "Ignores jumps on thin volume");
    }

    private static void feesMatchKalshiFormula() {
        // 7% × 100 × 0.5 × 0.5 = $1.75 for 100 contracts at 50¢.
        check(KalshiClient.fee(new BigDecimal("0.50"), 100).compareTo(new BigDecimal("1.75")) == 0, "Fee at 50¢ x100 is $1.75");
        check(KalshiClient.allIn(new BigDecimal("0.50")).compareTo(new BigDecimal("0.5175")) == 0, "All-in price at 50¢ is 51.75¢");
    }

    private static void parsesClaudeJson() {
        String reply = "I looked at several sources {like this}.\n\n{\"probability_yes\": 72, \"confidence\": \"medium\","
                + " \"summary\": \"Polls favor it, but {it} is close.\", \"key_points\": [\"a\"], \"sources\": []}";
        JSONObject parsed = ClaudeResearch.lastJsonObject(reply);
        check(parsed != null && parsed.optInt("probability_yes") == 72, "Pulls the final JSON out of Claude's reply");
        check(ClaudeResearch.lastJsonObject("no json here") == null, "Returns null when there is no JSON");
    }

    private static void weatherIsCalibrated() throws Exception {
        check(Math.abs(WeatherResearch.normal(0) - 0.5) < 1e-6 && Math.abs(WeatherResearch.normal(1.96) - 0.975) < 1e-3,
                "Normal curve math is right");
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("America/Denver"));
        java.time.LocalDate day = today.plusDays(1);
        String ruleDate = day.format(java.time.format.DateTimeFormatter.ofPattern("MMM d, uuuu", java.util.Locale.US));
        String tickerDate = day.format(java.time.format.DateTimeFormatter.ofPattern("uuMMMdd", java.util.Locale.US))
                .toUpperCase(java.util.Locale.US);
        JSONObject market = market("KXHIGHDEN-" + tickerDate + "-B55.5", "0.03", "0.98", "86400")
                .put("strike_type", "between").put("floor_strike", 55).put("cap_strike", 56)
                .put("rules_primary", "If the maximum temperature recorded at Denver (CLIDEN) for " + ruleDate
                        + ", is between 55-56° fahrenheit according to The Weather Company, then the market resolves to Yes.");
        // 31 ensemble runs all huddled around 55.5°F: the old model called this ~100%.
        JSONObject daily = new JSONObject().put("time", new JSONArray().put(today.toString()).put(day.toString()));
        JSONObject units = new JSONObject();
        for (int i = 0; i < 31; i++) {
            String key = i == 0 ? "temperature_2m_max" : String.format("temperature_2m_max_member%02d", i);
            daily.put(key, new JSONArray().put(50).put(55.2 + (i % 3) * 0.3));
            units.put(key, "°F");
        }
        JSONObject ensemble = new JSONObject().put("timezone", "America/Denver").put("daily", daily).put("daily_units", units);
        WeatherResearch.Estimate alone = WeatherResearch.estimate(market, ensemble, new java.util.HashMap<>(), today);
        check(alone != null && alone.probYes < 0.40, "Tight ensemble alone can't claim near-certainty for a 2°F bucket ("
                + (alone == null ? "null" : alone.probYes) + ")");
        java.util.Map<java.time.LocalDate, Double> nws = new java.util.HashMap<>();
        nws.put(day, 61.0);
        WeatherResearch.Estimate anchored = WeatherResearch.estimate(market, ensemble, nws, today);
        check(anchored != null && anchored.probYes < alone.probYes && anchored.mean > 58,
                "NWS forecast of 61°F pulls the center up and the bucket chance down (" + (anchored == null ? "null" : anchored.probYes) + ")");
    }

    private static void aiPickNeedsEdge() throws Exception {
        ClaudeResearch.Result research = new ClaudeResearch.Result();
        research.probabilityYes = 0.80;
        research.confidence = "high";
        research.summary = "Strong evidence.";
        JSONObject cheap = market("X", "0.60", "0.41", "86400").put("title", "Will X happen?");
        Scanner.Opportunity pick = Scanner.fromResearch(cheap, research);
        check(pick != null && pick.yes && pick.profitPerContract > 0.15, "AI at 80% vs 60¢ YES leans YES");
        JSONObject fair = market("Y", "0.79", "0.22", "86400").put("title", "Will Y happen?");
        check(Scanner.fromResearch(fair, research) == null, "No AI pick when price matches the estimate");
    }

    private static void paperBookGrades() throws Exception {
        ClaudeResearch.Result research = new ClaudeResearch.Result();
        research.probabilityYes = 0.80;
        JSONObject m = market("PAPER-A", "0.60", "0.41", "60").put("title", "Will A happen?").put("event_ticker", "PAPER");
        Scanner.Opportunity pick = Scanner.fromResearch(m, research);
        JSONObject bet = PaperBook.fromOpportunity(pick, 10, 0.80, 1000);
        check(bet != null && bet.getInt("contracts") == 16 && bet.getString("side").equals("yes")
                && Math.abs(bet.getDouble("cost") - 9.87) < 0.01, "Paper bet sizes $10 at the all-in price (" + bet + ")");
        List<JSONObject> bets = new ArrayList<>();
        bets.add(bet);
        check(PaperBook.alreadyOpen(bets, PaperBook.fromOpportunity(pick, 10, 0.80, 2000)), "Rescans don't double-log an open bet");
        check(PaperBook.pendingTickers(bets, Instant.now().plusSeconds(120)).contains("PAPER-A"), "Closed market is queued for grading");
        Map<String, JSONObject> results = new HashMap<>();
        results.put("PAPER-A", new JSONObject().put("status", "closed").put("result", ""));
        check(!PaperBook.settle(bet, results, 3000), "Waits while Kalshi hasn't posted a result");
        results.put("PAPER-A", new JSONObject().put("status", "finalized").put("result", "yes"));
        check(PaperBook.settle(bet, results, 3000) && bet.getString("status").equals("won")
                && Math.abs(bet.getDouble("payout") - 16) < 0.01, "YES result pays $1 a contract");
        JSONObject loser = PaperBook.fromOpportunity(pick, 10, null, 1000);
        loser.put("side", "no");
        PaperBook.settle(loser, results, 3000);
        bets.add(loser);
        PaperBook.Stats stats = PaperBook.stats(bets);
        check(stats.total.settled == 2 && stats.total.wins == 1 && Math.abs(stats.total.pnl() - (16 - 19.74)) < 0.02,
                "Scoreboard totals profit and win rate (" + stats.total.pnl() + ")");
        check(stats.byAi.get("With AI odds").settled == 1 && stats.byAi.get("Without AI").settled == 1,
                "Splits AI vs no-AI picks");
        check(stats.calibration[7].settled == 2, "80% picks land in the 70–80% calibration row");
        check(PaperBook.read(PaperBook.write(bets)).size() == 2, "Bets survive a save and reload");
    }

    private static void gasModelPrices() throws Exception {
        List<String> dates = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        java.time.LocalDate start = java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusWeeks(11);
        double[] prices = {3.02, 3.00, 3.03, 3.01, 2.99, 3.02, 3.00, 3.01, 3.03, 3.00, 3.02, 3.00};
        for (int i = 0; i < prices.length; i++) {
            dates.add(start.plusWeeks(i).toString());
            values.add(prices[i]);
        }
        EconModel.Gas gas = EconModel.gas(dates, values);
        check(gas != null && Math.abs(gas.latest - 3.00) < 1e-9 && gas.weeklyMove >= 0.025, "Gas model reads the latest price and weekly swing");
        JSONObject far = market("KXAAAGASW-A", "0.50", "0.51", "604800").put("strike_type", "greater").put("floor_strike", 3.30)
                .put("rules_primary", "If the AAA national average gas price is above $3.30...");
        Double p = EconModel.chance(gas, far);
        check(p != null && p < 0.02, "30¢ above today's price in a week is a long shot (" + p + ")");
        JSONObject near = market("KXAAAGASW-B", "0.50", "0.51", "604800").put("strike_type", "greater").put("floor_strike", 3.00)
                .put("rules_primary", "If the AAA national average gas price is above $3.00...");
        Double coin = EconModel.chance(gas, near);
        check(coin != null && coin > 0.35 && coin < 0.65, "At-the-money gas bracket is near a coin flip (" + coin + ")");
        JSONObject event = new JSONObject().put("title", "Gas prices this week").put("event_ticker", "KXAAAGASW-26DEC15")
                .put("category", "Economics").put("markets", new JSONArray().put(far).put(near));
        List<Scanner.Opportunity> out = new ArrayList<>();
        Map<String, Double> chances = new HashMap<>();
        EconModel.gasPicks(java.util.Collections.singletonList(event), gas, out, chances);
        Scanner.Opportunity pick = out.isEmpty() ? null : out.get(0);
        check(pick != null && !pick.yes && pick.econ && pick.badge.equals("Check first"),
                "Big model-market gap is flagged, not trusted (" + (pick == null ? "none" : pick.badge) + ")");
        check(chances.size() == 2, "Gas model gives a chance for every bracket");
        check(PaperBook.kindLabel(PaperBook.kindKey(pick)).startsWith("Gas price model"), "Gas picks score separately on the scoreboard");
    }

    /** A settled paper bet with a given cost, price-implied chance and outcome. */
    private static JSONObject settledBet(String kind, String category, double implied, boolean won) throws Exception {
        double cost = 10 * implied;
        return new JSONObject().put("kind", kind).put("category", category).put("status", won ? "won" : "lost")
                .put("cost", cost).put("payout", won ? 10.0 : 0.0).put("marketProb", implied).put("ourProb", implied + 0.1)
                .put("side", "yes");
    }

    private static void scoreboardIsHonest() throws Exception {
        List<JSONObject> few = new ArrayList<>();
        for (int i = 0; i < 6; i++) few.add(settledBet("MODEL", "Climate and Weather", 0.5, true));
        check(PaperBook.stats(few).total.verdict() == PaperBook.Verdict.TOO_EARLY,
                "6 straight wins is still too early to call an edge");

        List<JSONObject> lucky = new ArrayList<>();
        for (int i = 0; i < 20; i++) lucky.add(settledBet("AI", "Politics", 0.5, i < 11));
        PaperBook.Group luck = PaperBook.stats(lucky).total;
        check(luck.verdict() == PaperBook.Verdict.NO_EDGE, "11 of 20 at 50¢ is within luck, not an edge (" + luck.verdict() + ")");

        List<JSONObject> good = new ArrayList<>();
        for (int i = 0; i < 20; i++) good.add(settledBet("AI", "Politics", 0.5, i < 16));
        check(PaperBook.stats(good).total.verdict() == PaperBook.Verdict.EDGE, "16 of 20 at 50¢ beats the price");

        List<JSONObject> mixed = new ArrayList<>(good);
        for (int i = 0; i < 12; i++) mixed.add(settledBet("NEAR_SURE", "Sports", 0.9, i < 9));
        PaperBook.Stats stats = PaperBook.stats(mixed);
        check(stats.byKind.get("NEAR_SURE").verdict() == PaperBook.Verdict.LOSING, "9 of 12 at 90¢ loses money");
        String warn = PaperBook.warning(stats, "NEAR_SURE", "Sports");
        check(warn != null && warn.contains("losing on"), "Losing pick type gets a warning (" + warn + ")");
        check(PaperBook.warning(stats, "AI", "Politics") == null, "Winning pick type gets no warning");
        check(stats.total.brierOurs() >= 0 && stats.total.brierMarket() >= 0, "Accuracy scores are filled in");
    }

    private static void nearSureSkipsStalePrices() throws Exception {
        JSONObject event = new JSONObject().put("event_ticker", "EV").put("title", "Thing").put("category", "Economics");
        JSONObject fresh = market("OK", "0.92", "0.09", "86400");
        check(Scanner.staleReason(fresh, true) == null, "Tight, traded market counts as live");
        JSONObject wide = market("W", "0.92", "0.09", "86400").put("yes_bid_dollars", "0.80");
        check(run("nearSure", event, wide, Instant.now(), 14).isEmpty(), "Skips a 92¢ favorite with a 12¢ bid-ask gap");
        JSONObject quiet = market("Q", "0.92", "0.09", "86400").put("volume_24h", 0);
        check(run("nearSure", event, quiet, Instant.now(), 14).isEmpty(), "Skips a favorite nobody traded today");
        JSONObject off = market("O", "0.92", "0.09", "86400").put("last_price_dollars", "0.70");
        String why = Scanner.staleReason(off, true);
        check(why != null && why.contains("last trade") && run("nearSure", event, off, Instant.now(), 14).isEmpty(),
                "Skips a favorite whose last trade was far from the quote (" + why + ")");
        check(run("nearSure", event, fresh, Instant.now(), 14).size() == 1, "Still lists a live favorite");
    }

    private static void weatherLearnsCityBias() throws Exception {
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("America/Denver"));
        WeatherBias.Book book = new WeatherBias.Book();
        JSONArray settled = new JSONArray();
        java.time.format.DateTimeFormatter tickerFormat =
                java.time.format.DateTimeFormatter.ofPattern("uuMMMdd", java.util.Locale.US);
        for (int back = 1; back <= 10; back++) {
            java.time.LocalDate day = today.minusDays(back);
            book.recordForecast("KXHIGHDEN", day, 60.0); // we kept saying 60°F
            String date = day.format(tickerFormat).toUpperCase(java.util.Locale.US);
            settled.put(new JSONObject().put("ticker", "KXHIGHDEN-" + date + "-B57.5").put("result", "yes")
                    .put("strike_type", "between").put("floor_strike", 57).put("cap_strike", 58));
            settled.put(new JSONObject().put("ticker", "KXHIGHDEN-" + date + "-B59.5").put("result", "no")
                    .put("strike_type", "between").put("floor_strike", 59).put("cap_strike", 60));
        }
        int learned = book.learn("KXHIGHDEN", settled, today);
        WeatherBias.Correction fix = book.correction("KXHIGHDEN", today);
        check(learned == 10 && fix.days == 10 && fix.shift < -1.2 && fix.shift > -2.5,
                "Ten days of reading 2.5°F warm shifts Denver colder (" + learned + " days, " + fix.shift + ")");
        check(book.learn("KXHIGHDEN", settled, today) == 0, "Doesn't count the same settled day twice");
        WeatherBias.Book reloaded = WeatherBias.Book.parse(book.toString());
        check(Math.abs(reloaded.correction("KXHIGHDEN", today).shift - fix.shift) < 1e-9, "Learned misses survive a save and reload");
        check(new WeatherBias.Book().correction("KXHIGHDEN", today).shift == 0, "No history, no shift");
        check(book.correction("KXHIGHNY", today).shift == 0, "One city's misses don't move another city");
    }

    private static WeatherResearch.Estimate est(JSONObject market, double p, double low, double high, int days) {
        return new WeatherResearch.Estimate(market, p, low, high, 60, 3, 60, 60, 31, 0, days);
    }

    private static void weatherLongShotsWaitForData() throws Exception {
        JSONObject longShot = market("KXHIGHDEN-LS", "0.10", "0.91", "86400");
        WeatherResearch.Estimate learning = est(longShot, 0.25, 0.20, 0.30, 3);
        check(!Scanner.weatherAllowed(learning, true), "Weather long shot is paused while the city has 3 settled days");
        WeatherResearch.Estimate trusted = est(longShot, 0.25, 0.20, 0.30, 20);
        check(Scanner.weatherAllowed(trusted, true), "Weather long shot comes back after 20 settled days");
        WeatherResearch.Estimate shaky = est(longShot, 0.25, 0.08, 0.30, 20);
        check(!Scanner.weatherAllowed(shaky, true), "Even then, a long shot must survive a 1°F miss");
        check(Scanner.weatherAllowed(learning, false), "The favorite side of a learning city is still allowed");
        check(Math.abs(WeatherResearch.marketYes(longShot) - 0.095) < 1e-9, "Market chance is the bid/ask middle");
    }

    private static void favoritesNeedASecondOpinion() throws Exception {
        JSONObject event = new JSONObject().put("event_ticker", "EV").put("title", "Game").put("category", "Sports");
        JSONObject fav = market("FAV", "0.88", "0.13", "86400");
        List<Scanner.Opportunity> found = run("nearSure", event, fav, Instant.now(), 14);
        Scanner.backFavorites(found, new java.util.HashMap<>(), new java.util.HashMap<>());
        Scanner.Opportunity lead = found.isEmpty() ? null : found.get(0);
        check(lead != null && Double.isNaN(lead.modelChance) && "No edge yet".equals(lead.badge),
                "Favorite with only its price is a lead, not a pick");
        check(lead != null && PaperBook.fromOpportunity(lead, 10, null, 1000) == null, "Price-only favorite isn't paper-bet");

        java.util.Map<String, WeatherResearch.Estimate> weather = new java.util.HashMap<>();
        weather.put("FAV", est(fav, 0.97, 0.95, 0.98, 20));
        found = run("nearSure", event, fav, Instant.now(), 14);
        Scanner.backFavorites(found, weather, new java.util.HashMap<>());
        Scanner.Opportunity backed = found.get(0);
        JSONObject bet = PaperBook.fromOpportunity(backed, 10, null, 1000);
        check(!Double.isNaN(backed.modelChance) && bet != null && "NEAR_SURE_BACKED".equals(bet.optString("kind")),
                "Model at 97% vs an 88¢ favorite is a pick, logged separately");

        weather.put("FAV", est(fav, 0.91, 0.89, 0.93, 20));
        found = run("nearSure", event, fav, Instant.now(), 14);
        Scanner.backFavorites(found, weather, new java.util.HashMap<>());
        check(Double.isNaN(found.get(0).modelChance), "Model at 91% isn't enough for an 88¢ favorite (needs ~93%)");

        ClaudeResearch.Result ai = new ClaudeResearch.Result();
        ai.probabilityYes = 0.92;
        ai.confidence = "high";
        ai.summary = "Likely.";
        check(Scanner.fromResearch(fav.put("title", "Game"), ai) == null, "AI at 92% vs 88¢ favorite: not enough edge");
        ai.probabilityYes = 0.97;
        check(Scanner.fromResearch(fav, ai) != null, "AI at 97% vs 88¢ favorite: pick");
    }
}
