package com.marketedge.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Looks across every open Kalshi event for ways to make money:
 * price math that locks in a profit, near-certain contracts that settle soon,
 * our own weather model, and big recent moves worth researching.
 */
final class Scanner {
    enum Kind {
        FREE_MONEY("Free money"),
        MODEL("Model edge"),
        AI("AI pick"),
        NEAR_SURE("Likely win"),
        MOVER("Moving");

        final String label;

        Kind(String label) { this.label = label; }
    }

    static final class Opportunity {
        Kind kind;
        String title;
        String context;
        String badge;
        String why;
        String confidence;
        JSONObject market;
        JSONObject event;
        boolean yes = true;
        double marketChance = Double.NaN;
        double modelChance = Double.NaN;
        double profitPerContract;
        double score;
    }

    static final class Settings {
        int maxDays = 14;
        boolean includeWeather = true;
    }

    static final class Result {
        final List<Opportunity> opportunities = new ArrayList<>();
        final List<JSONObject> events = new ArrayList<>();
        final Map<String, WeatherResearch.Estimate> weather = new HashMap<>();
        int marketsChecked;
        Instant finishedAt;
    }

    interface Progress {
        void update(String message);
    }

    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 30;

    static Result scan(KalshiClient client, Settings settings, Progress progress) throws Exception {
        Result result = new Result();
        String cursor = "";
        for (int page = 0; page < MAX_PAGES; page++) {
            progress.update("Reading Kalshi events… " + result.events.size() + " so far");
            JSONObject payload = client.eventsWithMarkets(cursor, PAGE_SIZE);
            JSONArray rows = payload.optJSONArray("events");
            if (rows != null) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject event = rows.optJSONObject(i);
                    if (event != null && !event.optString("event_ticker").isEmpty()) result.events.add(event);
                }
            }
            String next = payload.optString("cursor", "");
            if (next.isEmpty() || next.equals(cursor)) break;
            cursor = next;
        }
        progress.update("Crunching " + result.events.size() + " events…");
        Instant now = Instant.now();
        List<Opportunity> found = new ArrayList<>();
        for (JSONObject event : result.events) {
            JSONArray markets = event.optJSONArray("markets");
            if (markets == null) continue;
            result.marketsChecked += markets.length();
            bundles(event, markets, found);
            for (int i = 0; i < markets.length(); i++) {
                JSONObject market = markets.optJSONObject(i);
                if (market == null || !tradable(market)) continue;
                nearSure(event, market, now, settings.maxDays, found);
                mover(event, market, found);
            }
        }
        if (settings.includeWeather) {
            for (WeatherResearch.City city : WeatherResearch.City.values()) {
                progress.update("Running the weather model for " + city.label + "…");
                try {
                    for (WeatherResearch.Estimate estimate : WeatherResearch.scan(client, city)) {
                        result.weather.put(estimate.market.optString("ticker"), estimate);
                        Opportunity weather = fromWeather(estimate, city);
                        if (weather != null) found.add(weather);
                    }
                } catch (Exception ignored) {
                    // One city failing should not sink the whole scan.
                }
            }
        }
        result.opportunities.addAll(rank(found));
        result.finishedAt = Instant.now();
        return result;
    }

    static boolean tradable(JSONObject market) {
        String status = market.optString("status");
        return ("active".equals(status) || "open".equals(status))
                && (market.optString("market_type").isEmpty() || "binary".equals(market.optString("market_type")));
    }

    static Instant closes(JSONObject market) {
        try {
            return Instant.parse(market.optString("close_time"));
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    static String until(Instant when) {
        if (when == null) return "";
        long hours = Duration.between(Instant.now(), when).toHours();
        if (hours < 1) return "closes within the hour";
        if (hours < 48) return "closes in " + hours + "h";
        long days = hours / 24;
        if (days < 60) return "closes in " + days + " days";
        return "closes in " + (days / 30) + " months";
    }

    static String label(JSONObject market) {
        String sub = market.optString("yes_sub_title");
        if (!sub.isEmpty()) return sub;
        String title = market.optString("title");
        return title.isEmpty() ? market.optString("ticker") : title;
    }

    static String cents(double dollars) {
        return Math.round(dollars * 100) + "¢";
    }

    static String percent(double share) {
        return Math.round(share * 100) + "%";
    }

    static String money(double dollars) {
        return String.format(Locale.US, dollars < 10 ? "$%.2f" : "$%,.0f", dollars);
    }

    /** Buying every NO (or every YES) in an event can lock in a profit when prices don't add up. */
    private static void bundles(JSONObject event, JSONArray markets, List<Opportunity> out) {
        if (!event.optBoolean("mutually_exclusive") || markets.length() < 2) return;
        double noCost = 0, yesCost = 0;
        boolean noComplete = true, yesComplete = true;
        int count = 0;
        for (int i = 0; i < markets.length(); i++) {
            JSONObject market = markets.optJSONObject(i);
            if (market == null || !tradable(market)) return;
            count++;
            BigDecimal no = KalshiClient.price(market, "no_ask");
            BigDecimal yes = KalshiClient.price(market, "yes_ask");
            if (no == null) noComplete = false; else noCost += KalshiClient.allIn(no).doubleValue();
            if (yes == null) yesComplete = false; else yesCost += KalshiClient.allIn(yes).doubleValue();
        }
        String context = event.optString("category", "Event") + " · " + until(closes(markets.optJSONObject(0)));
        if (noComplete && count >= 2) {
            double payout = count - 1;
            double profit = payout - noCost;
            if (profit >= 0.01) {
                Opportunity o = new Opportunity();
                o.kind = Kind.FREE_MONEY;
                o.event = event;
                o.title = event.optString("title");
                o.context = context;
                o.badge = "+" + cents(profit) + " locked";
                o.profitPerContract = profit;
                o.confidence = "Locked in by the rules";
                o.why = "Buy NO on all " + count + " outcomes for about " + money(noCost)
                        + " after fees. Only one of them can win, so at least " + (count - 1)
                        + " of your NO contracts pay $1 each: you collect " + money(payout)
                        + " or more. Profit: " + cents(profit) + " per set, whatever happens. "
                        + "Check each order book has enough contracts at these prices before you buy.";
                o.score = 1000 + profit / noCost * 100;
                out.add(o);
            }
        }
        if (yesComplete && count >= 2 && yesCost <= 0.99) {
            double profit = 1 - yesCost;
            Opportunity o = new Opportunity();
            o.kind = Kind.FREE_MONEY;
            o.event = event;
            o.title = event.optString("title");
            o.context = context;
            o.badge = "+" + cents(profit) + " if covered";
            o.profitPerContract = profit;
            o.confidence = "Only if one outcome must happen";
            o.why = "Buy YES on all " + count + " outcomes for about " + money(yesCost)
                    + " after fees. If one of them is guaranteed to happen, exactly one pays $1, so you make "
                    + cents(profit) + " per set. Read the rules first: if none of the listed outcomes can happen "
                    + "(an \"other\" result), you lose the whole " + money(yesCost) + ".";
            o.score = 800 + profit / yesCost * 100;
            out.add(o);
        }
    }

    /** A heavy favorite that settles soon is a short, high-probability trade. */
    private static void nearSure(JSONObject event, JSONObject market, Instant now, int maxDays,
                                 List<Opportunity> out) {
        Instant close = closes(market);
        if (close == null) return;
        double hours = Duration.between(now, close).toMinutes() / 60.0;
        if (hours < 1 || hours > maxDays * 24.0) return;
        double volume = KalshiClient.count(market, "volume");
        if (volume < 100) return;
        for (boolean yes : new boolean[]{true, false}) {
            BigDecimal ask = KalshiClient.price(market, yes ? "yes_ask" : "no_ask");
            if (ask == null || ask.doubleValue() < 0.85 || ask.doubleValue() > 0.985) continue;
            double cost = KalshiClient.allIn(ask).doubleValue();
            double gain = 1 - cost;
            if (gain / cost < 0.01) continue;
            double days = Math.max(hours / 24, 0.5);
            Opportunity o = new Opportunity();
            o.kind = Kind.NEAR_SURE;
            o.event = event;
            o.market = market;
            o.yes = yes;
            o.title = title(event, market);
            o.context = event.optString("category", "Market") + " · " + until(close);
            o.marketChance = ask.doubleValue();
            o.profitPerContract = gain;
            o.badge = (yes ? "YES " : "NO ") + "+" + String.format(Locale.US, "%.1f%%", gain / cost * 100);
            o.confidence = "Market says " + percent(ask.doubleValue());
            o.why = "Buy " + (yes ? "YES" : "NO") + " at " + cents(ask.doubleValue()) + " (" + cents(cost)
                    + " with fees) and collect $1 when it settles " + until(close).replace("closes ", "")
                    + ". That's a " + String.format(Locale.US, "%.1f%%", gain / cost * 100)
                    + " return if the favorite holds. The risk: if the " + percent(ask.doubleValue())
                    + " favorite loses, you lose the full " + cents(cost) + ".";
            o.score = gain / cost / days * 365;
            out.add(o);
        }
    }

    /** Big one-day swings often mean news. Worth a look, not a blind follow. */
    private static void mover(JSONObject event, JSONObject market, List<Opportunity> out) {
        BigDecimal last = KalshiClient.anyPrice(market, "last_price");
        BigDecimal previous = KalshiClient.anyPrice(market, "previous_price");
        if (last == null || previous == null || previous.signum() == 0) return;
        double change = last.doubleValue() - previous.doubleValue();
        double volume = KalshiClient.count(market, "volume_24h");
        if (Math.abs(change) < 0.10 || volume < 500) return;
        Opportunity o = new Opportunity();
        o.kind = Kind.MOVER;
        o.event = event;
        o.market = market;
        o.title = title(event, market);
        o.context = event.optString("category", "Market") + " · " + until(closes(market));
        o.marketChance = last.doubleValue();
        o.badge = (change > 0 ? "▲ " : "▼ ") + Math.round(Math.abs(change) * 100) + " pts";
        o.confidence = "Lead to research";
        o.why = "YES went from " + percent(previous.doubleValue()) + " to " + percent(last.doubleValue())
                + " in the last day on " + String.format(Locale.US, "%,.0f", volume)
                + " contracts traded. Something happened. Use Ask AI to see if the move went too far or not far enough.";
        o.score = Math.abs(change) * Math.log10(volume + 10);
        out.add(o);
    }

    private static Opportunity fromWeather(WeatherResearch.Estimate estimate, WeatherResearch.City city) {
        boolean yes = estimate.bestSideIsYes();
        if (!estimate.clearsStress(yes) && estimate.clearsStress(!yes)) yes = !yes;
        double ev = estimate.expectedValue(yes);
        if (ev < 0.02) return null;
        BigDecimal ask = KalshiClient.price(estimate.market, yes ? "yes_ask" : "no_ask");
        Opportunity o = new Opportunity();
        o.kind = Kind.MODEL;
        o.market = estimate.market;
        o.yes = yes;
        o.title = city.label + ": " + label(estimate.market);
        o.context = "Weather · " + until(closes(estimate.market));
        o.marketChance = ask == null ? Double.NaN : ask.doubleValue();
        o.modelChance = estimate.probability(yes);
        o.profitPerContract = ev;
        boolean solid = estimate.clearsStress(yes);
        boolean suspicious = !Double.isNaN(o.marketChance) && Math.abs(o.modelChance - o.marketChance) > 0.30;
        o.badge = suspicious ? "Check first" : "Lean " + (yes ? "YES" : "NO") + " +" + cents(ev);
        o.confidence = suspicious ? "Model and market disagree a lot. The market is usually right."
                : solid ? "Holds if the forecast is 1°F off" : "Shaky: a 1°F miss erases it";
        o.why = estimate.explain() + " That gives " + (yes ? "YES" : "NO") + " a " + percent(estimate.probability(yes))
                + " chance vs the market's " + percent(o.marketChance) + "."
                + (suspicious ? " A gap this big usually means the market knows something the model doesn't (station quirks, a front's timing). Ask the AI before betting."
                : " Expected profit about " + cents(ev) + " per $1 contract after fees.");
        o.score = suspicious ? 50 + ev : (solid ? 600 : 300) + ev * 100;
        return o;
    }

    static Opportunity fromResearch(JSONObject market, ClaudeResearch.Result research) {
        if (research == null || !tradable(market)) return null;
        double p = research.probabilityYes;
        BigDecimal yesAsk = KalshiClient.price(market, "yes_ask");
        BigDecimal noAsk = KalshiClient.price(market, "no_ask");
        double yesEdge = yesAsk == null ? -1 : p - KalshiClient.allIn(yesAsk).doubleValue();
        double noEdge = noAsk == null ? -1 : (1 - p) - KalshiClient.allIn(noAsk).doubleValue();
        boolean yes = yesEdge >= noEdge;
        double edge = Math.max(yesEdge, noEdge);
        if (edge < 0.03) return null;
        Opportunity o = new Opportunity();
        o.kind = Kind.AI;
        o.market = market;
        o.yes = yes;
        o.title = label(market).equals(market.optString("title")) ? market.optString("title")
                : market.optString("title") + " · " + label(market);
        o.context = "AI research · " + until(closes(market));
        BigDecimal ask = yes ? yesAsk : noAsk;
        o.marketChance = ask == null ? Double.NaN : ask.doubleValue();
        o.modelChance = yes ? p : 1 - p;
        o.profitPerContract = edge;
        o.badge = "Lean " + (yes ? "YES" : "NO") + " +" + cents(edge);
        o.confidence = "AI confidence: " + research.confidence;
        o.why = research.summary;
        o.score = ("high".equals(research.confidence) ? 500 : "medium".equals(research.confidence) ? 400 : 200)
                + edge * 100;
        return o;
    }

    private static String title(JSONObject event, JSONObject market) {
        String eventTitle = event.optString("title");
        String label = label(market);
        if (eventTitle.isEmpty()) return label;
        if (label.equals(market.optString("title")) || eventTitle.equals(label)) return eventTitle;
        return eventTitle + " · " + label;
    }

    private static int group(Kind kind) {
        return kind == Kind.FREE_MONEY ? 0 : kind == Kind.MODEL || kind == Kind.AI ? 1 : kind == Kind.NEAR_SURE ? 2 : 3;
    }

    /** Keeps the best idea per market and caps the noisy categories. */
    static List<Opportunity> rank(List<Opportunity> found) {
        Map<String, Opportunity> best = new HashMap<>();
        for (Opportunity o : found) {
            String key = o.market != null ? o.market.optString("ticker")
                    : o.event != null ? o.event.optString("event_ticker") + "#" + o.badge : o.title;
            Opportunity existing = best.get(key);
            if (existing == null || existing.score < o.score) best.put(key, o);
        }
        List<Opportunity> sorted = new ArrayList<>(best.values());
        Collections.sort(sorted, (a, b) -> group(a.kind) != group(b.kind)
                ? Integer.compare(group(a.kind), group(b.kind)) : Double.compare(b.score, a.score));
        List<Opportunity> capped = new ArrayList<>();
        int near = 0, movers = 0;
        for (Opportunity o : sorted) {
            if (o.kind == Kind.NEAR_SURE && ++near > 30) continue;
            if (o.kind == Kind.MOVER && ++movers > 20) continue;
            capped.add(o);
        }
        return capped;
    }
}
