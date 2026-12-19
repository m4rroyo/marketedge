package com.marketedge.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Gas-price model: starts from the latest official weekly US average (EIA, also on FRED),
 * spreads it out by how much gas usually moves per week, and prices each Kalshi bracket.
 * Kalshi settles on AAA's average, which runs a few cents off EIA, so that gap is part of
 * the uncertainty.
 */
final class EconModel {
    private EconModel() {}

    /** EIA vs AAA difference, in dollars (one standard deviation). */
    static final double BASIS = 0.06;

    static final class Gas {
        double latest;
        LocalDate asOf;
        double weeklyMove;
        double drift;

        /** Mean and spread of the price at a given moment. */
        double[] at(Instant when) {
            double weeks = Math.max(0.1, Duration.between(asOf.atStartOfDay().toInstant(ZoneOffset.UTC), when).toHours() / 168.0);
            double mean = latest + drift * Math.min(weeks, 4);
            double sigma = Math.sqrt(weeklyMove * weeklyMove * weeks + BASIS * BASIS);
            return new double[]{mean, sigma, weeks};
        }
    }

    /** Builds the model from oldest-first weekly prices. Null if there isn't enough data. */
    static Gas gas(List<String> dates, List<Double> values) {
        if (dates == null || values == null || values.size() < 5) return null;
        Gas gas = new Gas();
        gas.latest = values.get(values.size() - 1);
        try {
            gas.asOf = LocalDate.parse(dates.get(dates.size() - 1).substring(0, 10));
        } catch (RuntimeException e) {
            return null;
        }
        double sum = 0, squares = 0;
        int n = 0;
        for (int i = 1; i < values.size(); i++) {
            double change = values.get(i) - values.get(i - 1);
            sum += change;
            squares += change * change;
            n++;
        }
        double mean = sum / n;
        gas.weeklyMove = Math.max(0.025, Math.sqrt(Math.max(0, squares / n - mean * mean)) * 1.25);
        gas.drift = Math.max(-0.04, Math.min(0.04, mean * 0.5));
        return gas;
    }

    static boolean isGas(JSONObject event) {
        String text = (event.optString("title") + " " + event.optString("event_ticker")).toLowerCase(Locale.ROOT);
        return text.contains("gas price") || text.contains("gas prices") || text.contains("kxaaagas");
    }

    /** Chance the market resolves YES, or null if its strike shape isn't one we can price. */
    static Double chance(Gas gas, JSONObject market) {
        Instant close = Scanner.closes(market);
        if (close == null) return null;
        String rules = market.optString("rules_primary").toLowerCase(Locale.ROOT);
        if (!rules.contains("gas") || !rules.contains("aaa") || !(rules.contains("national") || rules.contains("for united states"))) return null;
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (gas.asOf.isAfter(today) || gas.asOf.isBefore(today.minusDays(10))) return null;
        double[] at = gas.at(close);
        double mean = at[0], sigma = at[1];
        String strike = market.optString("strike_type");
        double floor = market.optDouble("floor_strike", Double.NaN);
        double cap = market.optDouble("cap_strike", Double.NaN);
        switch (strike) {
            case "greater":
            case "greater_or_equal":
                if (Double.isNaN(floor)) return null;
                return 1 - WeatherResearch.normal((floor - mean) / sigma);
            case "less":
            case "less_or_equal":
                if (Double.isNaN(cap)) return null;
                return WeatherResearch.normal((cap - mean) / sigma);
            case "between":
                if (Double.isNaN(floor) || Double.isNaN(cap)) return null;
                return WeatherResearch.normal((cap - mean) / sigma) - WeatherResearch.normal((floor - mean) / sigma);
            default:
                return null;
        }
    }

    /** Model picks for every gas market in the events, plus our YES chance for each into chances. */
    static void gasPicks(List<JSONObject> events, Gas gas, List<Scanner.Opportunity> out, Map<String, Double> chances) {
        if (gas == null) return;
        for (JSONObject event : events) {
            if (!isGas(event)) continue;
            JSONArray markets = event.optJSONArray("markets");
            for (int i = 0; markets != null && i < markets.length(); i++) {
                JSONObject market = markets.optJSONObject(i);
                if (market == null || !Scanner.viewable(market)) continue;
                Double yesChance = chance(gas, market);
                if (yesChance == null) continue;
                chances.put(market.optString("ticker"), yesChance);
                Scanner.Opportunity pick = pick(event, market, gas, yesChance);
                if (pick != null) out.add(pick);
            }
        }
    }

    // Stress a one-basis-standard-deviation mismatch between weekly EIA and AAA.
    static double stress(Gas gas, JSONObject market, boolean yes) {
        Gas shifted = new Gas();
        shifted.asOf = gas.asOf;
        shifted.weeklyMove = gas.weeklyMove;
        shifted.drift = gas.drift;
        double worst = 1;
        for (int i = -1; i <= 1; i++) {
            shifted.latest = gas.latest + i*BASIS;
            Double p = chance(shifted, market);
            if (p == null) return Double.NaN;
            worst = Math.min(worst, yes ? p : 1-p);
        }
        return worst;
    }

    static Scanner.Opportunity pick(JSONObject event, JSONObject market, Gas gas, double yesChance) {
        BigDecimal yesAsk = KalshiClient.price(market, "yes_ask");
        BigDecimal noAsk = KalshiClient.price(market, "no_ask");
        double yesEdge = yesAsk == null ? -1 : yesChance - KalshiClient.allIn(yesAsk).doubleValue();
        double noEdge = noAsk == null ? -1 : (1 - yesChance) - KalshiClient.allIn(noAsk).doubleValue();
        boolean yes = yesEdge >= noEdge;
        double ev = Math.max(yesEdge, noEdge);
        if (ev < 0.03) return null;
        BigDecimal ask = yes ? yesAsk : noAsk;
        double[] at = gas.at(Scanner.closes(market));
        Scanner.Opportunity o = new Scanner.Opportunity();
        o.kind = Scanner.Kind.MODEL;
        o.econ = true;
        o.event = event;
        o.market = market;
        o.yes = yes;
        o.title = "Gas: " + Scanner.label(market);
        o.context = event.optString("category", "Economics") + " · " + Scanner.until(Scanner.closes(market));
        o.marketChance = ask.doubleValue();
        o.modelChance = yes ? yesChance : 1 - yesChance;
        o.profitPerContract = ev;
        boolean suspicious = Math.abs(o.modelChance - o.marketChance) > 0.30;
        o.badge = suspicious ? "Check first" : "Lean " + (yes ? "YES" : "NO") + " +" + Math.round(ev * 100) + "¢";
        o.confidence = suspicious ? "Model and market disagree a lot. The market is usually right."
                : at[2] > 3 ? "Weeks out: wide range" : "Based on the latest official price";
        o.why = String.format(Locale.US, "The latest official US average was $%.3f (week of %s). Gas usually moves about "
                        + "%.1f¢ a week, so by settlement we expect about $%.2f, give or take %.0f¢ (AAA runs a few cents off "
                        + "the official number). That gives %s a %d%% chance vs the market's %d%%.",
                gas.latest, gas.asOf, gas.weeklyMove * 100, at[0], at[1] * 100, yes ? "YES" : "NO",
                Math.round(o.modelChance * 100), Math.round(o.marketChance * 100))
                + (suspicious ? " A gap this big usually means the market knows something (a refinery outage, "
                + "a price spike already showing at the pump). Ask the AI before betting."
                : String.format(Locale.US, " Expected profit about %d¢ per $1 contract after fees.", Math.round(ev * 100)));
        o.score = suspicious ? 50 + ev : 400 + ev * 100;
        return o;
    }
}
