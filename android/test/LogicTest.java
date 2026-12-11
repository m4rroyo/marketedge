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
        List<Scanner.Opportunity> later = run("nearSure", event, market("L", "0.95", "0.06", "864000"), Instant.now(), 14);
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
        JSONObject m = market("PAPER-A", "0.60", "0.41", "-60").put("title", "Will A happen?").put("event_ticker", "PAPER");
        Scanner.Opportunity pick = Scanner.fromResearch(m, research);
        JSONObject bet = PaperBook.fromOpportunity(pick, 10, 0.80, 1000);
        check(bet != null && bet.getInt("contracts") == 16 && bet.getString("side").equals("yes")
                && Math.abs(bet.getDouble("cost") - 9.87) < 0.01, "Paper bet sizes $10 at the all-in price (" + bet + ")");
        List<JSONObject> bets = new ArrayList<>();
        bets.add(bet);
        check(PaperBook.alreadyOpen(bets, PaperBook.fromOpportunity(pick, 10, 0.80, 2000)), "Rescans don't double-log an open bet");
        check(PaperBook.pendingTickers(bets, Instant.now()).contains("PAPER-A"), "Closed market is queued for grading");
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
}
