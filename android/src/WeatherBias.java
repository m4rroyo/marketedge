package com.marketedge.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Iterator;
import java.util.Locale;

/**
 * Learns how far off our weather forecast usually runs for each city, from Kalshi's own
 * settlements, and nudges the next forecast by that much.
 *
 * Every scan saves the forecast high we made for each upcoming day. Once Kalshi settles that
 * day, the winning 2°F bracket tells us the real high (within half a degree), so we store
 * "real minus forecast". The average of the last month of those misses is the correction.
 *
 * Idea from AwpDemon/kalshi-weather-bot (MIT) and JHenzi/weatherbots: rolling per-city bias
 * correction learned from settled days. Written fresh here; no code copied.
 */
final class WeatherBias {
    private WeatherBias() {}

    /** Days of misses that count toward the correction. */
    static final int WINDOW_DAYS = 30;
    /** Fewest misses before we correct anything. */
    static final int MIN_DAYS = 3;
    /** With this many misses we also trust their spread over our built-in error guess. */
    static final int SPREAD_DAYS = 8;
    /** Never shift a forecast by more than this, in °F, whatever the history says. */
    static final double MAX_SHIFT = 4.0;

    private static final DateTimeFormatter TICKER_DATE = new DateTimeFormatterBuilder().parseCaseInsensitive()
            .appendPattern("uuMMMdd").toFormatter(Locale.US);

    /** The current book for the whole app. Load it from storage at startup, save it after scans. */
    static volatile Book shared = new Book();
    static volatile boolean loaded;

    static final class Correction {
        static final Correction NONE = new Correction(0, 0, Double.NaN);

        /** Degrees F to add to the forecast. */
        final double shift;
        /** How many settled days it's based on. */
        final int days;
        /** Typical size of a miss, °F (root mean square), or NaN if too few days. */
        final double spread;

        Correction(double shift, int days, double spread) {
            this.shift = shift;
            this.days = days;
            this.spread = spread;
        }
    }

    static final class Book {
        private final JSONObject forecasts;
        private final JSONObject misses;

        Book() {
            this(new JSONObject(), new JSONObject());
        }

        private Book(JSONObject forecasts, JSONObject misses) {
            this.forecasts = forecasts;
            this.misses = misses;
        }

        static Book parse(String stored) {
            try {
                if (stored == null || stored.isEmpty()) return new Book();
                JSONObject root = new JSONObject(stored);
                JSONObject f = root.optJSONObject("forecasts");
                JSONObject m = root.optJSONObject("misses");
                return new Book(f == null ? new JSONObject() : f, m == null ? new JSONObject() : m);
            } catch (Exception ignored) {
                return new Book();
            }
        }

        @Override public synchronized String toString() {
            try {
                return new JSONObject().put("forecasts", forecasts).put("misses", misses).toString();
            } catch (Exception ignored) {
                return "";
            }
        }

        /** Saves the uncorrected forecast high we made for a day. Later forecasts replace earlier ones. */
        synchronized void recordForecast(String series, LocalDate day, double rawHigh) {
            if (!Double.isFinite(rawHigh)) return;
            try {
                JSONObject city = forecasts.optJSONObject(series);
                if (city == null) forecasts.put(series, city = new JSONObject());
                city.put(day.toString(), Math.round(rawHigh * 10) / 10.0);
            } catch (Exception ignored) {
                // Skip this one.
            }
        }

        /**
         * Reads settled Kalshi markets for one city. For each day whose winning bracket is a
         * 2°F range and that we forecast, stores real minus forecast. Returns how many new days.
         */
        synchronized int learn(String series, JSONArray settled, LocalDate today) {
            int added = 0;
            if (settled == null) return 0;
            try {
                JSONObject cityForecasts = forecasts.optJSONObject(series);
                JSONObject cityMisses = misses.optJSONObject(series);
                if (cityMisses == null) misses.put(series, cityMisses = new JSONObject());
                for (int i = 0; i < settled.length(); i++) {
                    JSONObject market = settled.optJSONObject(i);
                    if (market == null || !"yes".equalsIgnoreCase(market.optString("result"))) continue;
                    if (!"between".equals(market.optString("strike_type"))) continue;
                    double floor = market.optDouble("floor_strike", Double.NaN);
                    double cap = market.optDouble("cap_strike", Double.NaN);
                    if (!Double.isFinite(floor) || !Double.isFinite(cap) || cap < floor || cap - floor > 3) continue;
                    LocalDate day = dayOf(series, market.optString("ticker"));
                    if (day == null || cityMisses.has(day.toString())) continue;
                    double forecast = cityForecasts == null ? Double.NaN
                            : cityForecasts.optDouble(day.toString(), Double.NaN);
                    if (!Double.isFinite(forecast)) continue;
                    double actual = (floor + cap) / 2;
                    cityMisses.put(day.toString(), Math.round((actual - forecast) * 10) / 10.0);
                    added++;
                }
                prune(forecasts, today.minusDays(45));
                prune(misses, today.minusDays(90));
            } catch (Exception ignored) {
                // Keep what we have.
            }
            return added;
        }

        /** The shift to apply to this city's next forecast, from misses in the last month. */
        synchronized Correction correction(String series, LocalDate today) {
            JSONObject cityMisses = misses.optJSONObject(series);
            if (cityMisses == null) return Correction.NONE;
            LocalDate cutoff = today.minusDays(WINDOW_DAYS);
            int n = 0;
            double sum = 0, squares = 0;
            Iterator<String> keys = cityMisses.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                try {
                    if (LocalDate.parse(key).isBefore(cutoff)) continue;
                } catch (RuntimeException ignored) {
                    continue;
                }
                double miss = cityMisses.optDouble(key, Double.NaN);
                if (!Double.isFinite(miss)) continue;
                n++;
                sum += miss;
                squares += miss * miss;
            }
            if (n < MIN_DAYS) return new Correction(0, n, Double.NaN);
            // Shrink toward zero on short histories so three odd days can't swing the model much.
            double shift = sum / n * n / (n + 4.0);
            shift = Math.max(-MAX_SHIFT, Math.min(MAX_SHIFT, shift));
            double spread = n >= SPREAD_DAYS ? Math.sqrt(squares / n) : Double.NaN;
            return new Correction(shift, n, spread);
        }

        synchronized int days(String series) {
            JSONObject cityMisses = misses.optJSONObject(series);
            return cityMisses == null ? 0 : cityMisses.length();
        }
    }

    /** The date in a ticker like KXHIGHNY-26DEC12-B45.5, or null. */
    static LocalDate dayOf(String series, String ticker) {
        if (ticker == null || !ticker.startsWith(series + "-")) return null;
        String[] parts = ticker.split("-");
        if (parts.length < 3) return null;
        try {
            return LocalDate.parse(parts[1], TICKER_DATE);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static void prune(JSONObject byCity, LocalDate before) {
        Iterator<String> cities = byCity.keys();
        while (cities.hasNext()) {
            JSONObject days = byCity.optJSONObject(cities.next());
            if (days == null) continue;
            java.util.List<String> old = new java.util.ArrayList<>();
            Iterator<String> keys = days.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                try {
                    if (LocalDate.parse(key).isBefore(before)) old.add(key);
                } catch (RuntimeException ignored) {
                    old.add(key);
                }
            }
            for (String key : old) days.remove(key);
        }
    }
}
