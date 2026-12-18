package com.marketedge.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Fake-money bets that grade the scanner. Every pick becomes a fixed-size paper bet; when
 * Kalshi settles the market we score it. Bets are plain JSON so they can live in preferences.
 */
final class PaperBook {
    private PaperBook() {}

    static final String MANUAL = "MANUAL";

    /** Turns a scanner pick into a paper bet, or null if it isn't something you'd bet on. */
    static JSONObject fromOpportunity(Scanner.Opportunity o, double stake, Double aiYes, long now) {
        try {
            if (o.kind == Scanner.Kind.MOVER) return null;
            // A favorite with nothing but its price behind it is a lead, not a bet.
            if (o.kind == Scanner.Kind.NEAR_SURE && Double.isNaN(o.modelChance)) return null;
            JSONObject bet = base(o.yes, now);
            JSONArray legs = new JSONArray();
            double perUnit;
            int units;
            if (o.kind == Scanner.Kind.FREE_MONEY) {
                if (o.legs == null || o.legs.isEmpty()) return null;
                for (JSONObject leg : o.legs) legs.put(leg(leg));
                int payout = o.yes ? 1 : o.legs.size() - 1;
                perUnit = payout - o.profitPerContract;
                if (perUnit <= 0) return null;
                units = (int) Math.floor(stake / perUnit);
                if (units < 1) return null;
                if (o.sets > 0) units = Math.min(units, o.sets);
                bet.put("eventTicker", o.event == null ? "" : o.event.optString("event_ticker"));
                bet.put("category", o.event == null ? "Other" : o.event.optString("category", "Other"));
                bet.put("ourProb", 1.0);
                bet.put("marketProb", Math.min(1.0, perUnit / payout));
                bet.put("verified", o.sets > 0);
                bet.put("close", o.close == null ? "" : o.close.toString());
            } else {
                if (o.market == null) return null;
                BigDecimal ask = KalshiClient.price(o.market, o.yes ? "yes_ask" : "no_ask");
                if (ask == null || ask.doubleValue() <= 0 || ask.doubleValue() >= 1) return null;
                perUnit = KalshiClient.allIn(ask).doubleValue();
                units = (int) Math.floor(stake / perUnit);
                if (units < 1) return null;
                if (o.verifiedQuantity > 0) {
                    units = o.verifiedQuantity;
                    perUnit = o.verifiedCost / units;
                    if (o.verifiedCost > stake || !Scanner.current(o)) return null;
                }
                legs.put(leg(o.market));
                bet.put("eventTicker", o.market.optString("event_ticker"));
                bet.put("category", o.event != null ? o.event.optString("category", categoryGuess(o))
                        : categoryGuess(o));
                bet.put("marketProb", ask.doubleValue());
                if (!Double.isNaN(o.modelChance)) bet.put("ourProb", o.modelChance);
                else bet.put("ourProb", ask.doubleValue());
                bet.put("close", o.market.optString("close_time"));
            }
            bet.put("kind", kindKey(o));
            bet.put("title", o.title == null ? "" : o.title);
            bet.put("legs", legs);
            bet.put("contracts", units);
            bet.put("cost", round(perUnit * units));
            bet.put("confidence", o.confidence == null ? "" : o.confidence);
            if (aiYes != null) bet.put("aiYes", aiYes);
            bet.put("auto", true);
            return bet;
        } catch (Exception error) {
            return null;
        }
    }

    /** A bet you placed yourself from the market screen. */
    static JSONObject manual(JSONObject market, boolean yes, int contracts, double cost, Double ourYes, Double aiYes,
                             String category, long now) {
        try {
            BigDecimal ask = KalshiClient.price(market, yes ? "yes_ask" : "no_ask");
            JSONObject bet = base(yes, now);
            bet.put("kind", MANUAL);
            bet.put("title", market.optString("title") + (Scanner.label(market).equals(market.optString("title"))
                    ? "" : " · " + Scanner.label(market)));
            bet.put("eventTicker", market.optString("event_ticker"));
            bet.put("category", category == null || category.isEmpty() ? "Other" : category);
            bet.put("legs", new JSONArray().put(leg(market)));
            bet.put("contracts", contracts);
            bet.put("cost", round(cost));
            double implied = ask == null ? cost / contracts : ask.doubleValue();
            bet.put("marketProb", implied);
            bet.put("ourProb", ourYes == null ? implied : yes ? ourYes : 1 - ourYes);
            if (aiYes != null) bet.put("aiYes", aiYes);
            bet.put("close", market.optString("close_time"));
            bet.put("confidence", "Your pick");
            bet.put("auto", false);
            return bet;
        } catch (Exception error) {
            return null;
        }
    }

    private static JSONObject base(boolean yes, long now) throws Exception {
        JSONObject bet = new JSONObject();
        bet.put("id", Long.toString(now, 36) + Integer.toString((int) (Math.random() * 1_000_000), 36));
        bet.put("side", yes ? "yes" : "no");
        bet.put("opened", now);
        bet.put("status", "open");
        return bet;
    }

    private static JSONObject leg(JSONObject market) throws Exception {
        return new JSONObject().put("ticker", market.optString("ticker")).put("label", Scanner.label(market));
    }

    private static String categoryGuess(Scanner.Opportunity o) {
        if (o.kind == Scanner.Kind.MODEL) return "Climate and Weather";
        String context = o.context == null ? "" : o.context;
        int dot = context.indexOf(" · ");
        return dot > 0 ? context.substring(0, dot) : "Other";
    }

    static String kindKey(Scanner.Opportunity o) {
        switch (o.kind) {
            case FREE_MONEY: return o.yes ? "FREE_YES" : "FREE_NO";
            case MODEL:
                if (o.model != null) return o.model;
                String base = o.econ ? "GAS_MODEL" : "MODEL";
                return o.badge != null && o.badge.startsWith("Check") ? base + "_FLAGGED" : base;
            case NEAR_SURE: return Double.isNaN(o.modelChance) ? "NEAR_SURE" : "NEAR_SURE_BACKED";
            default: return o.kind.name();
        }
    }

    static String kindLabel(String key) {
        switch (key) {
            case "FREE_NO": return "Free money (NO sets)";
            case "FREE_YES": return "Free money (YES sets)";
            case "MODEL": return "Weather model";
            case "MODEL_FLAGGED": return "Weather model, flagged \"check first\"";
            case "GAS_MODEL": return "Gas price model";
            case "GAS_MODEL_FLAGGED": return "Gas price model, flagged \"check first\"";
            case "AI": return "AI picks";
            case "NEAR_SURE": return "Near-sure favorites";
            case "NEAR_SURE_BACKED": return "Near-sure, model-backed";
            case MANUAL: return "Your own picks";
            default: return key;
        }
    }

    /** True if an open bet already covers this market and side, so a rescan doesn't double up. */
    static boolean alreadyOpen(List<JSONObject> bets, JSONObject bet) {
        String key = key(bet);
        for (JSONObject other : bets) {
            if ("open".equals(other.optString("status")) && key.equals(key(other))) return true;
        }
        return false;
    }

    private static String key(JSONObject bet) {
        JSONArray legs = bet.optJSONArray("legs");
        String first = legs == null || legs.length() == 0 ? "" : legs.optJSONObject(0).optString("ticker");
        return bet.optString("kind") + "|" + first + "|" + bet.optString("side") + "|" + (legs == null ? 0 : legs.length());
    }

    /** Tickers whose results we still need. */
    static List<String> pendingTickers(List<JSONObject> bets, Instant now) {
        List<String> tickers = new ArrayList<>();
        for (JSONObject bet : bets) {
            if (!"open".equals(bet.optString("status"))) continue;
            Instant close = parse(bet.optString("close"));
            if (close != null && close.isAfter(now)) continue;
            JSONArray legs = bet.optJSONArray("legs");
            for (int i = 0; legs != null && i < legs.length(); i++) {
                String ticker = legs.optJSONObject(i).optString("ticker");
                if (!tickers.contains(ticker)) tickers.add(ticker);
            }
        }
        return tickers;
    }

    /**
     * Grades a bet once every leg has a result. Returns true if it changed.
     * A voided leg refunds its share of the cost.
     */
    static boolean settle(JSONObject bet, Map<String, JSONObject> markets, long now) {
        try {
            if (!"open".equals(bet.optString("status"))) return false;
            JSONArray legs = bet.optJSONArray("legs");
            if (legs == null || legs.length() == 0) return false;
            String side = bet.optString("side");
            int contracts = bet.optInt("contracts", 1);
            double cost = bet.optDouble("cost", 0);
            double payout = 0;
            int voided = 0;
            for (int i = 0; i < legs.length(); i++) {
                JSONObject market = markets.get(legs.optJSONObject(i).optString("ticker"));
                if (market == null) return false;
                String result = market.optString("result", "").toLowerCase(Locale.ROOT);
                String status = market.optString("status", "").toLowerCase(Locale.ROOT);
                boolean done = status.equals("settled") || status.equals("finalized") || status.equals("determined");
                if (result.equals("yes") || result.equals("no")) {
                    if (result.equals(side)) payout += contracts;
                } else if (done || result.equals("void")) {
                    voided++;
                    payout += cost / legs.length();
                } else {
                    return false;
                }
            }
            payout = round(payout);
            bet.put("payout", payout);
            bet.put("settled", now);
            bet.put("status", voided == legs.length() ? "void" : payout > cost + 0.004 ? "won" : "lost");
            return true;
        } catch (Exception error) {
            return false;
        }
    }

    // ------------------------------------------------------------------ scoring

    static final class Group {
        final String name;
        int settled;
        int wins;
        double staked;
        double returned;
        double impliedSum;
        double oursSum;
        /** Squared misses of our odds and of the price paid, for Brier scores (lower is better). */
        double brierOursSum;
        double brierMarketSum;
        int open;
        double openStake;

        Group(String name) { this.name = name; }

        double brierOurs() { return settled == 0 ? Double.NaN : brierOursSum / settled; }
        double brierMarket() { return settled == 0 ? Double.NaN : brierMarketSum / settled; }

        /** Win rate minus the chance the price implied, in points. Positive means we beat the price. */
        double edgeVsPrice() { return settled == 0 ? Double.NaN : winRate() - implied(); }

        /**
         * The honest call on this group. Won't say "edge" on fewer than {@link #MIN_SETTLED} settled
         * bets, and needs the win rate to beat the price by more than luck alone usually gives
         * (one standard error). Losing money on a real sample is flagged, whatever the odds said.
         * Idea from ryanfrigo/kalshi-ai-trading-bot (MIT): measure edge against the price paid, refuse thin samples.
         */
        Verdict verdict() {
            if (settled < MIN_SETTLED) return Verdict.TOO_EARLY;
            if (pnl() < -0.005) return Verdict.LOSING;
            double p = Math.max(0.02, Math.min(0.98, implied()));
            double luck = Math.sqrt(p * (1 - p) / settled);
            return edgeVsPrice() > luck ? Verdict.EDGE : Verdict.NO_EDGE;
        }

        double pnl() { return returned - staked; }
        double winRate() { return settled == 0 ? Double.NaN : wins / (double) settled; }
        double implied() { return settled == 0 ? Double.NaN : impliedSum / settled; }
        double ours() { return settled == 0 ? Double.NaN : oursSum / settled; }
        double roi() { return staked == 0 ? Double.NaN : pnl() / staked; }
    }

    static final int MIN_SETTLED = 10;

    enum Verdict {
        TOO_EARLY("Too early to tell"),
        EDGE("Beating the price"),
        NO_EDGE("No clear edge yet"),
        LOSING("Losing money");

        final String label;

        Verdict(String label) { this.label = label; }
    }

    /** One plain line on where a group stands. */
    static String verdictLine(Group g) {
        switch (g.verdict()) {
            case TOO_EARLY:
                return "Too early to tell: " + g.settled + " of " + MIN_SETTLED + " settled bets needed.";
            case LOSING:
                return String.format(Locale.US, "Losing money: %s over %d settled bets. Treat these picks with suspicion.",
                        signedMoney(g.pnl()), g.settled);
            case EDGE:
                return String.format(Locale.US, "Beating the price: won %.0f%% vs %.0f%% the price implied, over %d bets.",
                        g.winRate() * 100, g.implied() * 100, g.settled);
            default:
                return String.format(Locale.US, "No clear edge yet: won %.0f%% vs %.0f%% the price implied. "
                        + "That gap is within normal luck for %d bets.", g.winRate() * 100, g.implied() * 100, g.settled);
        }
    }

    /**
     * A warning for a new pick if its pick type or category has been losing money on the
     * scoreboard, or null. Checks pick type first since that's the more specific signal.
     */
    static String warning(Stats stats, String kindKey, String category) {
        Group kind = stats.byKind.get(kindKey);
        if (kind != null && kind.verdict() == Verdict.LOSING) {
            return "Your scoreboard is losing on " + kind.name + ": " + signedMoney(kind.pnl()) + " over "
                    + kind.settled + " settled bets.";
        }
        Group cat = category == null ? null : stats.byCategory.get(category);
        if (cat != null && cat.verdict() == Verdict.LOSING) {
            return "Your scoreboard is losing on " + cat.name + " picks: " + signedMoney(cat.pnl()) + " over "
                    + cat.settled + " settled bets.";
        }
        return null;
    }

    /** Category a scanner pick will be filed under on the scoreboard. */
    static String categoryOf(Scanner.Opportunity o) {
        return o.event != null ? o.event.optString("category", categoryGuess(o)) : categoryGuess(o);
    }

    private static String signedMoney(double value) {
        return (value < 0 ? "-$" : "+$") + String.format(Locale.US, "%.2f", Math.abs(value));
    }

    static final class Stats {
        final Group total = new Group("All picks");
        final Map<String, Group> byKind = new LinkedHashMap<>();
        final Map<String, Group> byCategory = new LinkedHashMap<>();
        final Map<String, Group> byAi = new LinkedHashMap<>();
        /** Ten-point buckets of "our chance" against how often those bets really won. */
        final Group[] calibration = new Group[10];
    }

    static Stats stats(List<JSONObject> bets) {
        Stats stats = new Stats();
        stats.byAi.put("With AI odds", new Group("With AI odds"));
        stats.byAi.put("Without AI", new Group("Without AI"));
        for (int i = 0; i < 10; i++) stats.calibration[i] = new Group((i * 10) + "–" + (i * 10 + 10) + "%");
        for (JSONObject bet : bets) {
            String status = bet.optString("status");
            if (status.equals("void")) continue;
            String kind = bet.optString("kind");
            Group byKind = stats.byKind.computeIfAbsent(kind, k -> new Group(kindLabel(k)));
            String category = bet.optString("category", "Other");
            Group byCategory = stats.byCategory.computeIfAbsent(category, Group::new);
            Group byAi = stats.byAi.get(bet.has("aiYes") ? "With AI odds" : "Without AI");
            double ours = bet.optDouble("ourProb", bet.optDouble("marketProb", 0.5));
            int bucket = Math.max(0, Math.min(9, (int) Math.floor(ours * 10 - 1e-9)));
            Group[] targets = {stats.total, byKind, byCategory, byAi, stats.calibration[bucket]};
            for (Group g : targets) add(g, bet, ours);
        }
        return stats;
    }

    private static void add(Group g, JSONObject bet, double ours) {
        double cost = bet.optDouble("cost", 0);
        if ("open".equals(bet.optString("status"))) {
            g.open++;
            g.openStake += cost;
            return;
        }
        g.settled++;
        if ("won".equals(bet.optString("status"))) g.wins++;
        g.staked += cost;
        g.returned += bet.optDouble("payout", 0);
        double implied = bet.optDouble("marketProb", 0.5);
        double outcome = "won".equals(bet.optString("status")) ? 1 : 0;
        g.impliedSum += implied;
        g.oursSum += ours;
        g.brierOursSum += (ours - outcome) * (ours - outcome);
        g.brierMarketSum += (implied - outcome) * (implied - outcome);
    }

    // ------------------------------------------------------------------ storage

    static List<JSONObject> read(String stored) {
        List<JSONObject> bets = new ArrayList<>();
        if (stored == null || stored.isEmpty()) return bets;
        try {
            JSONArray array = new JSONArray(stored);
            for (int i = 0; i < array.length(); i++) {
                JSONObject bet = array.optJSONObject(i);
                if (bet != null) bets.add(bet);
            }
        } catch (Exception ignored) {
            // Corrupt store: start over rather than crash.
        }
        return bets;
    }

    static String write(List<JSONObject> bets) {
        JSONArray array = new JSONArray();
        for (JSONObject bet : bets) array.put(bet);
        return array.toString();
    }

    private static Instant parse(String value) {
        try {
            return value == null || value.isEmpty() ? null : Instant.parse(value);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static double round(double value) {
        return Math.round(value * 100) / 100.0;
    }
}
