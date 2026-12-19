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
        double floor = Double.NaN;
        double verifiedCost;
        int verifiedQuantity;
        Instant checkedAt;
        Instant expiresAt;
        String model;
        double score;
        List<JSONObject> legs;
        Instant close;
        double days;
        int sets;
        /** Priced by the gas model rather than the weather model. */
        boolean econ;
    }

    static final class Settings {
        int maxDays = 7;
        double budget = 20;
        String feed = "";
        boolean includeWeather = true;
        /** Set from the UI to wrap up early with whatever has been found. */
        volatile boolean stop;
        /** Kalshi categories to leave out, like "Crypto". */
        java.util.Set<String> skip = new java.util.HashSet<>();
        /** Oldest-first weekly US gas prices from EIA/FRED, if the user has a key. */
        List<String> gasDates;
        List<Double> gasValues;
    }

    static final String[] CATEGORIES = {"Politics", "Elections", "Economics", "Financials", "Climate and Weather",
            "Sports", "Entertainment", "Science and Technology", "Companies", "World", "Health", "Social",
            "Transportation", "Mentions"};

    static java.util.Set<String> skipSet(String stored) {
        java.util.Set<String> set = new java.util.HashSet<>();
        if (stored == null) return set;
        for (String part : stored.split("\\|")) if (!part.trim().isEmpty()) set.add(part.trim());
        return set;
    }

    static String skipString(java.util.Set<String> set) {
        return String.join("|", set);
    }

    /** Crypto series tickers, so they can be dropped before we spend time loading their events. */
    static boolean looksCrypto(String eventTicker) {
        String t = eventTicker.toUpperCase(java.util.Locale.ROOT);
        for (String coin : new String[]{"BTC", "ETH", "SOL", "XRP", "DOGE", "SHIBA", "SHIB", "BNB", "ADA", "LTC", "AVAX", "HYPE", "SUI", "LINK"}) {
            if ((t.startsWith("KX" + coin) || t.startsWith(coin + "-")) && !t.startsWith("KXSOLAR")) return true;
        }
        return false;
    }

    static final class Result {
        final List<Opportunity> opportunities = new ArrayList<>();
        final List<JSONObject> events = new ArrayList<>();
        final Map<String, WeatherResearch.Estimate> weather = new HashMap<>();
        /** Our YES chance from the econ models, by market ticker. */
        final Map<String, Double> econ = new HashMap<>();
        int marketsChecked;
        Instant finishedAt;
    }

    interface Progress {
        void update(String message);
    }

    private static final int PAGE_SIZE = 200;
    private static final int MAX_PAGES = 30;

    static Result scan(KalshiClient client, Settings settings, Progress progress) throws Exception {
        Result result = new Result();
        settings.maxDays = Math.min(7, Math.max(1, settings.maxDays));
        String cursor = "";
        long started = System.currentTimeMillis();
        for (int page = 0; page < MAX_PAGES; page++) {
            if (settings.stop || System.currentTimeMillis() - started > 90_000) break;
            progress.update("Reading Kalshi events… " + result.events.size() + " so far");
            JSONObject payload = client.eventsWithMarkets(cursor, PAGE_SIZE);
            JSONArray rows = payload.optJSONArray("events");
            if (rows != null) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject event = rows.optJSONObject(i);
                    if (eligibleEvent(event)) result.events.add(event);
                }
            }
            String next = payload.optString("cursor", "");
            if (next.isEmpty() || next.equals(cursor)) break;
            cursor = next;
        }
        try {
            progress.update("Finding everything that closes in the next " + settings.maxDays + " days…");
            java.util.Set<String> known = new java.util.HashSet<>();
            for (JSONObject event : result.events) known.add(event.optString("event_ticker"));
            Instant start = Instant.now();
            result.events.addAll(client.eventsClosingBetween(start, start.plusSeconds(settings.maxDays * 86400L), known,
                    10, 300, System.currentTimeMillis() + 60_000, () -> settings.stop, settings.skip, progress));
        } catch (Exception ignored) {
            // Keep what the main pass found.
        }
        result.events.removeIf(e -> !eligibleEvent(e));
        if (!settings.skip.isEmpty()) {
            result.events.removeIf(event -> settings.skip.contains(event.optString("category"))
                    || (settings.skip.contains("Crypto") && looksCrypto(event.optString("event_ticker"))));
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
        if (settings.gasValues != null) {
            progress.update("Running the gas price model…");
            EconModel.gasPicks(result.events, EconModel.gas(settings.gasDates, settings.gasValues), found, result.econ);
        }
        if (settings.includeWeather && !settings.skip.contains("Climate and Weather")) {
            for (WeatherResearch.City city : WeatherResearch.City.values()) {
                if (settings.stop) break;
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
        backFavorites(found, result.weather, result.econ);
        if (!settings.feed.isEmpty()) {
            try { addFeed(client, settings, found); }
            catch (Exception unavailable) { progress.update("Weekly feed unavailable. Checking local models…"); }
        }
        Instant deadline = Instant.now().plus(Duration.ofDays(settings.maxDays));
        found.removeIf(o -> o.legs != null ? o.legs.stream().anyMatch(m -> !tradable(m) || closes(m).isAfter(deadline))
                : !tradable(o.market) || closes(o.market).isAfter(deadline));
        verifyBundles(client, found, progress);
        found.removeIf(o -> o.kind == Kind.FREE_MONEY && o.sets <= 0);
        for (Opportunity o : new ArrayList<>(found)) {
            if (o.market == null || o.kind == Kind.MOVER || Double.isNaN(o.modelChance)) continue;
            WeatherResearch.Estimate wx = result.weather.get(o.market.optString("ticker"));
            if (o.model == null && wx != null) o.floor = wx.lower(o.yes);
            if (o.model == null && wx == null && settings.gasValues != null) {
                EconModel.Gas gas = EconModel.gas(settings.gasDates, settings.gasValues);
                if (gas != null) o.floor = EconModel.stress(gas, o.market, o.yes);
            }
            if (settings.stop || !verify(client, o, settings.budget)) found.remove(o);
        }
        found.removeIf(o -> o.checkedAt != null && !current(o));
        result.opportunities.addAll(rank(found));
        result.finishedAt = Instant.now();
        return result;
    }

    static boolean crypto(JSONObject row) {
        String text = (row.optString("title") + " " + row.optString("category") + " "
                + row.optString("rules_primary") + " " + row.optString("rules_secondary")).toLowerCase(Locale.ROOT);
        return looksCrypto(row.optString("event_ticker")) || looksCrypto(row.optString("ticker"))
                || looksCrypto(row.optString("series_ticker"))
                || text.matches("(?s).*\\b(crypto\\w*|bitcoin|ethereum|ether|solana|dogecoin|stablecoins?|altcoins?|"
                    + "blockchain|memecoins?|btc|eth|xrp|bnb|usdc|usdt|litecoin|cardano|doge|defi|polkadot|"
                    + "shiba inu|digital assets?|token price)\\b.*");
    }

    static boolean eligibleEvent(JSONObject event) {
        if (event == null || crypto(event)) return false;
        JSONArray rows = event.optJSONArray("markets");
        for (int i = 0; rows != null && i < rows.length(); ++i)
            if (viewable(rows.optJSONObject(i))) return true;
        return false;
    }

    static boolean current(Opportunity o) {
        Instant at = Instant.now();
        return o.checkedAt != null && !o.checkedAt.isBefore(at.minusSeconds(120))
                && (o.expiresAt == null || o.expiresAt.isAfter(at)) && tradable(o.market);
    }

    static boolean verify(KalshiClient client, Opportunity o, double budget) {
        if (!tradable(o.market) || o.modelChance < .60 || !Double.isFinite(o.floor)
                || o.market.optString("rules_primary").trim().isEmpty()
                || staleReason(o.market, o.yes) != null) return false;
        try {
            JSONObject book = client.book(o.market.getString("ticker"));
            List<KalshiClient.Level> asks = KalshiClient.offers(book, o.yes);
            List<KalshiClient.Level> other = KalshiClient.offers(book, !o.yes);
            if (asks.isEmpty() || other.isEmpty()) return false;
            double ask = asks.get(0).price.doubleValue();
            double spread = ask + other.get(0).price.doubleValue() - 1;
            if (spread < -1e-9 || spread > MAX_SPREAD+1e-9 || Math.abs(ask-o.modelChance) > .30) return false;
            int n = KalshiClient.affordable(asks, BigDecimal.valueOf(budget));
            KalshiClient.Quote q = KalshiClient.estimate(asks, n);
            if (q == null || (KalshiClient.estimate(asks, n+1) == null
                    && budget-q.cost.doubleValue() >= asks.get(asks.size()-1).price.doubleValue()+.02)) return false;
            double cost = q.cost.doubleValue()/n;
            if (!(o.floor > cost && o.modelChance-cost >= .05)) return false;
            o.checkedAt = Instant.now();
            o.verifiedCost = q.cost.doubleValue();
            o.verifiedQuantity = n;
            o.profitPerContract = o.modelChance-cost;
            o.marketChance = ask;
            o.score = 400 + 100*(o.floor-cost);
            o.badge = (o.yes ? "YES" : "NO") + " +" + cents(o.profitPerContract);
            o.confidence = n + " contracts · " + money(o.verifiedCost) + " · stressed edge " + cents(o.floor-cost);
            o.why = "Model " + percent(o.modelChance) + ", stress case " + percent(o.floor)
                    + ", break-even " + percent(cost) + " with estimated fees. " + (o.model == null
                    ? "Check the settlement source and unexpected changes before relying on this estimate." : o.why);
            return current(o);
        } catch (Exception unavailable) { return false; }
    }

    /** Optional operator-hosted feed. Re-check rules and depth directly with the exchange. */
    static void addFeed(KalshiClient client, Settings settings, List<Opportunity> found) throws Exception {
        if (!settings.feed.startsWith("https://")) return;
        JSONArray rows = KalshiClient.jsonFrom(settings.feed + "/api/weekly").getJSONArray("rows");
        for (int i = 0; i < Math.min(100, rows.length()) && !settings.stop; i++) {
            try {
                JSONObject f = rows.getJSONObject(i);
                String ticker = f.getString("ticker");
                if (!ticker.matches("[A-Za-z0-9_.-]{1,150}") || looksCrypto(ticker)) continue;
                JSONObject m = client.market(ticker);
                if (!tradable(m) || !ticker.equals(m.getString("ticker")) || !m.getString("rules_primary").equals(f.getString("rules_primary"))
                        || !m.optString("rules_secondary").equals(f.getString("rules_secondary"))) continue;
                JSONObject event = client.event(m.getString("event_ticker"));
                if (crypto(event) || settings.skip.contains(event.optString("category"))) continue;
                Opportunity o = new Opportunity();
                o.kind = Kind.MODEL;
                o.market = m;
                o.event = event;
                o.yes = f.getBoolean("yes");
                o.model = f.getString("model");
                o.modelChance = f.getDouble("p");
                o.floor = f.getDouble("lower");
                if (!(0 <= o.floor && o.floor <= o.modelChance && o.modelChance <= 1)) continue;
                o.expiresAt = Instant.parse(f.getString("expires"));
                if (!o.expiresAt.isAfter(Instant.now())) continue;
                o.title = label(m);
                o.context = o.model + " · " + until(closes(m));
                o.why = f.getString("method");
                found.add(o);
            } catch (Exception unavailable) { /* One stale binding must not invalidate other forecasts. */ }
        }
    }

    /** A live, non-crypto binary market with any close date: fine to browse, watch, research or paper-buy by hand. */
    static boolean viewable(JSONObject market) {
        if (market == null || crypto(market)) return false;
        Instant end = closes(market);
        if (end == null || !end.isAfter(Instant.now())) return false;
        String status = market.optString("status");
        return ("active".equals(status) || "open".equals(status))
                && (market.optString("market_type").isEmpty() || "binary".equals(market.optString("market_type")));
    }

    /** What the automatic scanner may pick: viewable and closing within seven days. */
    static boolean tradable(JSONObject market) {
        return viewable(market) && !closes(market).isAfter(Instant.now().plusSeconds(604800));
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
        List<JSONObject> legs = new ArrayList<>();
        Instant last = null;
        for (int i = 0; i < markets.length(); i++) {
            JSONObject market = markets.optJSONObject(i);
            if (market == null || !tradable(market)) return;
            legs.add(market);
            Instant close = closes(market);
            if (close != null && (last == null || close.isAfter(last))) last = close;
            BigDecimal no = KalshiClient.price(market, "no_ask");
            BigDecimal yes = KalshiClient.price(market, "yes_ask");
            if (no == null) noComplete = false; else noCost += KalshiClient.allIn(no).doubleValue();
            if (yes == null) yesComplete = false; else yesCost += KalshiClient.allIn(yes).doubleValue();
        }
        int count = legs.size();
        if (count < 2 || legs.size() > 40) return;
        if (noComplete && (count - 1) - noCost >= 0.01) out.add(bundle(event, legs, false, noCost, count - 1, last));
        if (yesComplete && 1 - yesCost >= 0.01) out.add(bundle(event, legs, true, yesCost, 1, last));
    }

    private static Opportunity bundle(JSONObject event, List<JSONObject> legs, boolean yes, double cost, int payout,
                                      Instant close) {
        Opportunity o = new Opportunity();
        o.kind = Kind.FREE_MONEY;
        o.event = event;
        o.legs = legs;
        o.yes = yes;
        o.close = close;
        o.title = event.optString("title");
        o.context = event.optString("category", "Event");
        o.profitPerContract = payout - cost;
        describeBundle(o, cost, payout, 0);
        return o;
    }

    /** Fills in the badge, explanation and rank. sets is 0 until the order books are checked. */
    private static void describeBundle(Opportunity o, double cost, int payout, int sets) {
        int count = o.legs.size();
        double profit = payout - cost;
        double days = o.close == null ? 365 : Math.max(0.5, Duration.between(Instant.now(), o.close).toHours() / 24.0);
        double perYear = profit / cost / days * 365;
        String side = o.yes ? "YES" : "NO";
        String depth = sets > 0 ? " The order books have enough for about " + sets + " sets right now, about "
                + money(profit * sets) + " total." : " Check that each order book has contracts at these prices first.";
        String lockup = " Your " + money(cost) + " is tied up until it settles " + until(o.close).replace("closes ", "")
                + ", so that's about " + String.format(Locale.US, "%.0f%%", perYear * 100) + " a year.";
        if (!o.yes) {
            o.badge = "+" + cents(profit) + " locked";
            o.confidence = sets > 0 ? "Locked in by the rules · " + sets + " sets available" : "Locked in by the rules";
            o.why = "Buy NO on all " + count + " outcomes for about " + money(cost) + " a set, fees included. "
                    + "Only one can win, so at least " + payout + " of your NO contracts pay $1 each. You make "
                    + cents(profit) + " a set no matter what." + depth + lockup;
            o.score = 1000 + Math.min(perYear, 5) * 100;
        } else {
            o.badge = "+" + cents(profit) + " if covered";
            o.confidence = "Only if one outcome must happen";
            o.why = "Buy YES on all " + count + " outcomes for about " + money(cost) + " a set, fees included. "
                    + "If one of them is certain to happen, exactly one pays $1, so you make " + cents(profit)
                    + ". Read the rules first: if none of them can win (an \"other\" result), you lose the whole "
                    + money(cost) + "." + depth + lockup;
            o.score = 800 + Math.min(perYear, 5) * 100;
        }
        o.context = o.event.optString("category", "Event") + " · " + until(o.close)
                + (sets > 0 ? " · " + count + " " + side + " legs" : "");
        o.profitPerContract = profit;
        o.days = days;
        o.sets = sets;
    }

    /**
     * Re-prices each bundle against live order books: how many full sets can be bought
     * while every set still profits, using real fill prices and fees.
     */
    static void verifyBundles(KalshiClient client, List<Opportunity> found, Progress progress) {
        List<Opportunity> bundles = new ArrayList<>();
        for (Opportunity o : found) if (o.kind == Kind.FREE_MONEY) bundles.add(o);
        int index = 0;
        for (Opportunity o : bundles) {
            progress.update("Checking order books for free-money plays (" + (++index) + " of " + bundles.size() + ")…");
            try {
                List<List<KalshiClient.Level>> books = new ArrayList<>();
                for (JSONObject leg : o.legs) books.add(KalshiClient.offers(client.book(leg.optString("ticker")), o.yes));
                int payout = o.yes ? 1 : o.legs.size() - 1;
                int low = 0, high = 2000;
                while (low < high) {
                    int mid = (low + high + 1) / 2;
                    double cost = setCost(books, mid);
                    if (!Double.isNaN(cost) && payout * mid - cost >= 0.01 * mid) low = mid;
                    else high = mid - 1;
                }
                if (low == 0) {
                    found.remove(o);
                    continue;
                }
                double cost = setCost(books, low) / low;
                describeBundle(o, cost, payout, low);
            } catch (Exception error) {
                // Couldn't check: keep it, still marked "check first".
            }
        }
    }

    private static double setCost(List<List<KalshiClient.Level>> books, int sets) {
        double total = 0;
        for (List<KalshiClient.Level> offers : books) {
            KalshiClient.Quote quote = KalshiClient.estimate(offers, sets);
            if (quote == null) return Double.NaN;
            total += quote.cost.doubleValue();
        }
        return total;
    }

    /** A heavy favorite that settles soon is a short, high-probability trade. */
    private static void nearSure(JSONObject event, JSONObject market, Instant now, int maxDays,
                                 List<Opportunity> out) {
        Instant close = closes(market);
        if (close == null) return;
        double hours = Duration.between(now, close).toMinutes() / 60.0;
        if (!tradable(market) || hours < 1 || hours > Math.min(7, maxDays) * 24.0) return;
        double volume = KalshiClient.count(market, "volume");
        if (volume < 100) return;
        for (boolean yes : new boolean[]{true, false}) {
            BigDecimal ask = KalshiClient.price(market, yes ? "yes_ask" : "no_ask");
            if (ask == null || ask.doubleValue() < 0.85 || ask.doubleValue() > 0.985) continue;
            if (staleReason(market, yes) != null) continue;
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

    /** A side priced at least this high is a favorite: small win, big loss. */
    static final double FAVORITE = 0.80;
    /**
     * How many points our own chance must beat a favorite's all-in price (fee included) by.
     * A 90¢ favorite wins 10¢ and loses 90¢, so being a few points too hopeful turns it into a
     * loser fast. The first scoreboard: favorites won 82% when the prices needed 85%.
     */
    static final double FAVORITE_EDGE = 0.05;

    /** Extra chance over the all-in price a pick needs: more for favorites, whose losses are lopsided. */
    static double edgeNeeded(double price, double usual) {
        return Math.max(.05, price >= FAVORITE ? Math.max(usual, FAVORITE_EDGE) : usual);
    }

    /**
     * A favorite's price alone isn't an edge. Keeps it as a pick only if the weather or gas model
     * says it wins clearly more often than the price needs; otherwise it stays on the list as a
     * lead to research, and it isn't paper-bet.
     */
    static void backFavorites(List<Opportunity> found, Map<String, WeatherResearch.Estimate> weather,
                              Map<String, Double> econ) {
        for (Opportunity o : found) {
            if (o.kind != Kind.NEAR_SURE || o.market == null) continue;
            String ticker = o.market.optString("ticker");
            WeatherResearch.Estimate estimate = weather == null ? null : weather.get(ticker);
            Double econYes = econ == null ? null : econ.get(ticker);
            if (estimate != null) {
                back(o, estimate.probability(o.yes), "Weather model", estimate.clearsStress(o.yes));
            } else if (econYes != null) {
                back(o, o.yes ? econYes : 1 - econYes, "Gas model", true);
            } else {
                back(o, Double.NaN, null, false);
            }
        }
    }

    private static void back(Opportunity o, double ours, String source, boolean steady) {
        BigDecimal ask = KalshiClient.price(o.market, o.yes ? "yes_ask" : "no_ask");
        if (ask == null) return;
        double cost = KalshiClient.allIn(ask).doubleValue();
        double need = Math.min(0.995, cost + FAVORITE_EDGE);
        if (Double.isFinite(ours) && steady && ours >= need) {
            o.modelChance = ours;
            o.profitPerContract = ours - cost;
            o.confidence = source + " says " + percent(ours) + ", needs " + percent(need);
            o.why += " " + source + " puts it at " + percent(ours) + ", clearing the " + percent(need)
                    + " bar (the " + cents(cost) + " all-in price plus " + Math.round(FAVORITE_EDGE * 100) + " points).";
            o.score += 2000;
            return;
        }
        double losses = cost / Math.max(0.001, 1 - cost);
        o.modelChance = Double.NaN;
        o.badge = "No edge yet";
        o.confidence = Double.isFinite(ours) ? source + " says " + percent(ours) + ", needs " + percent(need)
                : "Price only. Needs a second opinion";
        o.why += " The price alone isn't an edge: favorites tend to win about as often as their price says, and here one "
                + "loss wipes out about " + Math.round(losses) + " wins. It only counts as a pick if our model or the AI "
                + "says it wins at least " + percent(need) + " (the all-in price plus " + Math.round(FAVORITE_EDGE * 100)
                + " points). Not paper-bet until then.";
        o.score = Math.min(o.score, 999) / 1000;
    }

    /** Widest gap between bid and ask we still trust as a real price for a favorite. */
    static final double MAX_SPREAD = 0.05;

    /**
     * Why this side's price can't be trusted right now, or null if it looks live: no bid at all,
     * a wide bid-ask gap, no trades in the last day, or a last trade far from today's quote.
     * A favorite's ask can sit there for hours after the odds move, and nobody's buying it.
     * Idea from damianabrol/kalshi-calibration-study: its biggest fake "edge" (80¢+ weather
     * contracts winning less than priced) went away once stale and off-quote prices were dropped.
     */
    static String staleReason(JSONObject market, boolean yes) {
        BigDecimal ask = KalshiClient.price(market, yes ? "yes_ask" : "no_ask");
        BigDecimal bid = KalshiClient.price(market, yes ? "yes_bid" : "no_bid");
        if (bid == null) {
            BigDecimal otherAsk = KalshiClient.price(market, yes ? "no_ask" : "yes_ask");
            if (otherAsk != null) bid = BigDecimal.ONE.subtract(otherAsk);
        }
        if (ask == null) return "no one is selling";
        if (bid == null || bid.signum() <= 0) return "no one is bidding";
        double spread = ask.doubleValue() - bid.doubleValue();
        if (spread > MAX_SPREAD + 1e-9) return "the bid is " + cents(spread) + " under the ask";
        if (KalshiClient.count(market, "volume_24h") < 1) return "nothing traded in the last day";
        BigDecimal last = KalshiClient.anyPrice(market, "last_price");
        if (last != null && last.signum() > 0) {
            double side = yes ? last.doubleValue() : 1 - last.doubleValue();
            if (side < bid.doubleValue() - 0.03 || side > ask.doubleValue() + 0.03) {
                return "the last trade (" + cents(side) + ") is far from today's quote";
            }
        }
        return null;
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
        if (!weatherAllowed(estimate, yes)) {
            if (!weatherAllowed(estimate, !yes)) return null;
            yes = !yes;
        }
        double ev = estimate.expectedValue(yes);
        BigDecimal sideAsk = KalshiClient.price(estimate.market, yes ? "yes_ask" : "no_ask");
        if (sideAsk == null || ev < edgeNeeded(sideAsk.doubleValue(), 0.02)) return null;
        BigDecimal ask = sideAsk;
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

    /**
     * Long shots are paused while a city is still learning its forecast misses, and after that
     * they must survive a 1°F forecast miss.
     */
    static boolean weatherAllowed(WeatherResearch.Estimate estimate, boolean yes) {
        BigDecimal ask = KalshiClient.price(estimate.market, yes ? "yes_ask" : "no_ask");
        if (ask == null) return false;
        if (ask.doubleValue() >= WeatherResearch.LONG_SHOT) return true;
        return !estimate.longShotPaused(yes) && estimate.clearsStress(yes);
    }

    static Opportunity fromResearch(JSONObject market, ClaudeResearch.Result research) {
        if (research == null || !viewable(market)) return null;
        double p = research.probabilityYes;
        BigDecimal yesAsk = KalshiClient.price(market, "yes_ask");
        BigDecimal noAsk = KalshiClient.price(market, "no_ask");
        double yesEdge = yesAsk == null ? -1 : p - KalshiClient.allIn(yesAsk).doubleValue();
        double noEdge = noAsk == null ? -1 : (1 - p) - KalshiClient.allIn(noAsk).doubleValue();
        boolean yes = yesEdge >= noEdge;
        double edge = Math.max(yesEdge, noEdge);
        BigDecimal sideAsk = yes ? yesAsk : noAsk;
        if (!Double.isFinite(p) || p < 0 || p > 1 || (yes ? p : 1-p) < .60 || sideAsk == null || edge < edgeNeeded(sideAsk.doubleValue(), 0.03)) return null;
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
            if (existing == null || (existing.checkedAt == null && o.checkedAt != null)
                    || ((existing.checkedAt == null) == (o.checkedAt == null) && existing.score < o.score)) best.put(key, o);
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
