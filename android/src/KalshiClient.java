package com.marketedge.app;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.Comparator;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

final class KalshiClient {
    private static final String BASE = "https://api.elections.kalshi.com/trade-api/v2";
    private static final BigDecimal ONE = BigDecimal.ONE;
    private static final BigDecimal FEE_RATE = new BigDecimal("0.07");

    JSONObject markets(String cursor, boolean includeCombos, int limit) throws Exception {
        return get("/markets?status=open&limit=" + limit + (includeCombos ? "" : "&mve_filter=exclude")
                + (cursor.isEmpty() ? "" : "&cursor=" + encode(cursor)));
    }

    JSONObject weather(String series) throws Exception {
        return get("/markets?status=open&limit=100&series_ticker=" + encode(series));
    }

    /** Recently settled markets in a series, with their results. */
    JSONObject settled(String series) throws Exception {
        return get("/markets?status=settled&limit=200&series_ticker=" + encode(series));
    }

    JSONObject events(String cursor) throws Exception {
        return get("/events?status=open&limit=100" + (cursor.isEmpty() ? "" : "&cursor=" + encode(cursor)));
    }

    JSONObject eventsWithMarkets(String cursor, int limit) throws Exception {
        return get("/events?status=open&with_nested_markets=true&limit=" + limit
                + (cursor.isEmpty() ? "" : "&cursor=" + encode(cursor)));
    }

    /**
     * Events with a market closing between two times that aren't in known yet, busiest first.
     * The events list comes back in Kalshi's own order and runs to thousands of pages, so
     * short-dated markets can be missed; the markets endpoint filters by close time directly.
     * Stops at maxEvents, at the deadline, or when stop says so, and returns what it has.
     */
    List<JSONObject> eventsClosingBetween(Instant from, Instant to, Set<String> known, int maxPages, int maxEvents,
                                          long deadline, java.util.function.BooleanSupplier stop,
                                          Set<String> skip, Scanner.Progress progress) throws Exception {
        boolean noCrypto = skip.contains("Crypto");
        java.util.Map<String, Double> volume = new java.util.HashMap<>();
        String cursor = "";
        int seen = 0;
        for (int page = 0; page < maxPages; page++) {
            if (stop.getAsBoolean() || System.currentTimeMillis() > deadline) break;
            JSONObject payload = get("/markets?limit=1000&mve_filter=exclude&min_close_ts=" + from.getEpochSecond()
                    + "&max_close_ts=" + to.getEpochSecond() + (cursor.isEmpty() ? "" : "&cursor=" + encode(cursor)));
            JSONArray rows = payload.optJSONArray("markets");
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject market = rows.optJSONObject(i);
                if (market == null || !Scanner.tradable(market)) continue;
                seen++;
                String event = market.optString("event_ticker");
                if (event.isEmpty() || known.contains(event) || (noCrypto && Scanner.looksCrypto(event))) continue;
                double v = count(market, "volume_24h") + count(market, "volume") * 0.05;
                volume.put(event, volume.getOrDefault(event, 0.0) + v);
            }
            progress.update("Checked " + seen + " markets closing soon · " + volume.size() + " new events");
            String next = payload.optString("cursor", "");
            if (rows == null || rows.length() == 0 || next.isEmpty() || next.equals(cursor)) break;
            cursor = next;
        }
        List<String> all = new ArrayList<>();
        for (java.util.Map.Entry<String, Double> entry : volume.entrySet()) if (entry.getValue() > 0) all.add(entry.getKey());
        all.sort((a, b) -> Double.compare(volume.get(b), volume.get(a)));
        if (all.size() > maxEvents) all = new ArrayList<>(all.subList(0, maxEvents));
        List<JSONObject> events = new ArrayList<>();
        for (int i = 0; i < all.size(); i += 25) {
            if (stop.getAsBoolean() || System.currentTimeMillis() > deadline) break;
            List<String> batch = all.subList(i, Math.min(all.size(), i + 25));
            try {
                JSONObject payload = get("/events?with_nested_markets=true&limit=200&tickers=" + encode(String.join(",", batch)));
                JSONArray rows = payload.optJSONArray("events");
                for (int j = 0; rows != null && j < rows.length(); j++) {
                    JSONObject event = rows.optJSONObject(j);
                    if (event != null && !event.optString("event_ticker").isEmpty()
                            && !skip.contains(event.optString("category"))) events.add(event);
                }
            } catch (Exception skipped) {
                // One bad batch shouldn't sink the rest.
            }
            progress.update("Loading markets closing soon… " + events.size() + " of " + all.size() + " events");
        }
        return events;
    }

    JSONObject event(String ticker) throws Exception {
        return get("/events/" + encode(ticker) + "?with_nested_markets=true").getJSONObject("event");
    }

    JSONObject market(String ticker) throws Exception {
        return get("/markets/" + encode(ticker)).getJSONObject("market");
    }

    JSONObject book(String ticker) throws Exception {
        return get("/markets/" + encode(ticker) + "/orderbook");
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
    }

    private JSONObject get(String path) throws Exception {
        return jsonFrom(BASE + path);
    }

    static JSONObject jsonFrom(String address) throws Exception {
        return Http.getJson(address, null);
    }

    /** Reads a count such as volume, preferring the newer fixed-point "_fp" field. */
    static double count(JSONObject row, String key) {
        BigDecimal modern = decimal(row.optString(key + "_fp", ""));
        if (modern != null) return modern.doubleValue();
        BigDecimal legacy = decimal(row.optString(key, ""));
        return legacy == null ? 0 : legacy.doubleValue();
    }

    /** Last traded or previous-day price in dollars, or null. */
    static BigDecimal anyPrice(JSONObject row, String key) {
        BigDecimal modern = decimal(row.optString(key + "_dollars", ""));
        BigDecimal legacy = decimal(row.optString(key, ""));
        BigDecimal value = modern != null ? modern : legacy == null ? null : legacy.movePointLeft(2);
        return value != null && value.signum() >= 0 && value.compareTo(ONE) <= 0 ? value : null;
    }

    static BigDecimal fee(BigDecimal price, int contracts) {
        return FEE_RATE.multiply(price).multiply(ONE.subtract(price)).multiply(BigDecimal.valueOf(contracts))
                .setScale(2, RoundingMode.CEILING);
    }

    /** Price plus estimated taker fee per contract, assuming a 100-contract order. */
    static BigDecimal allIn(BigDecimal price) {
        return price.add(fee(price, 100).divide(BigDecimal.valueOf(100), 4, RoundingMode.CEILING));
    }

    static BigDecimal price(JSONObject row, String side) {
        BigDecimal modern = decimal(row.optString(side + "_dollars", ""));
        BigDecimal legacy = decimal(row.optString(side, ""));
        return validPrice(modern != null ? modern : legacy == null ? null : legacy.movePointLeft(2));
    }

    private static BigDecimal decimal(String text) {
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static BigDecimal validPrice(BigDecimal price) {
        return price != null && price.signum() > 0 && price.compareTo(ONE) < 0 ? price : null;
    }

    static final class Level {
        final BigDecimal price;
        final int size;

        Level(BigDecimal price, int size) {
            this.price = price;
            this.size = size;
        }
    }

    static List<Level> offers(JSONObject response, boolean yes) {
        String opposite = yes ? "no" : "yes";
        JSONObject book = response.optJSONObject("orderbook_fp");
        if (book == null) book = response.optJSONObject("orderbook");
        List<Level> levels = new ArrayList<>();
        if (book == null) return levels;
        JSONArray rows = book.optJSONArray(opposite + "_dollars");
        boolean dollars = rows != null;
        if (rows == null) rows = book.optJSONArray(opposite);
        if (rows == null) rows = book.optJSONArray(yes ? "false" : "true");
        if (rows == null) return levels;
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = rows.optJSONArray(i);
            if (row == null || row.length() != 2) continue;
            BigDecimal bid = decimal(row.optString(0, ""));
            BigDecimal size = decimal(row.optString(1, ""));
            if (!dollars && bid != null) bid = bid.movePointLeft(2);
            if (validPrice(bid) != null && size != null && size.compareTo(ONE) >= 0) {
                levels.add(new Level(ONE.subtract(bid), size.min(new BigDecimal(10000)).intValue()));
            }
        }
        levels.sort(Comparator.comparing(level -> level.price));
        return levels;
    }

    static final class Quote {
        final BigDecimal premium;
        final BigDecimal fees;
        final BigDecimal cost;

        Quote(BigDecimal premium, BigDecimal fees) {
            this.premium = premium;
            this.fees = fees;
            this.cost = premium.add(fees);
        }
    }

    static Quote estimate(List<Level> offers, int quantity) {
        if (quantity < 1 || quantity > 10000) return null;
        int remaining = quantity;
        BigDecimal premium = BigDecimal.ZERO;
        BigDecimal fees = BigDecimal.ZERO;
        for (Level level : offers) {
            int fill = Math.min(remaining, level.size);
            BigDecimal contracts = BigDecimal.valueOf(fill);
            premium = premium.add(level.price.multiply(contracts));
            fees = fees.add(FEE_RATE.multiply(level.price).multiply(ONE.subtract(level.price))
                    .multiply(contracts).setScale(2, RoundingMode.CEILING));
            remaining -= fill;
            if (remaining == 0) return new Quote(premium, fees);
        }
        return null;
    }

    static int affordable(List<Level> offers, BigDecimal cash) {
        int low = 0;
        int high = 10000;
        while (low < high) {
            int middle = (low + high + 1) / 2;
            Quote quote = estimate(offers, middle);
            if (quote != null && quote.cost.compareTo(cash) <= 0) low = middle;
            else high = middle - 1;
        }
        return low;
    }
}
