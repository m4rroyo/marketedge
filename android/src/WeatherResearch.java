package com.marketedge.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class WeatherResearch {
    enum City {
        NYC("New York City", "CLINYC", "KXHIGHNY", "America/New_York", 40.779, -73.969),
        CHICAGO("Chicago", "CLIMDW", "KXHIGHCHI", "America/Chicago", 41.786, -87.752),
        MIAMI("Miami", "CLIMIA", "KXHIGHMIA", "America/New_York", 25.796, -80.287),
        LOS_ANGELES("Los Angeles", "CLILAX", "KXHIGHLAX", "America/Los_Angeles", 33.942, -118.408),
        AUSTIN("Austin", "CLIAUS", "KXHIGHAUS", "America/Chicago", 30.194, -97.67),
        DENVER("Denver", "CLIDEN", "KXHIGHDEN", "America/Denver", 39.856, -104.673),
        PHILADELPHIA("Philadelphia", "CLIPHL", "KXHIGHPHIL", "America/New_York", 39.873, -75.227);

        final String label, station, series, zone;
        final double lat, lon;

        City(String label, String station, String series, String zone, double lat, double lon) {
            this.label = label;
            this.station = station;
            this.series = series;
            this.zone = zone;
            this.lat = lat;
            this.lon = lon;
        }

        @Override public String toString() { return label; }
    }

    private static final Pattern RULE = Pattern.compile(
            "If the maximum temperature recorded at ([A-Za-z ]+) \\(CL(I[A-Z]+)\\) for "
            + "([A-Za-z]{3} \\d{1,2}, \\d{4}), is (greater than|less than|between) (-?\\d+)(?:-(-?\\d+))?° fahrenheit "
            + "according to The Weather Company, then the market resolves to Yes\\.",
            Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter RULE_DATE = DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.US);
    private static final DateTimeFormatter TICKER_DATE = new DateTimeFormatterBuilder().parseCaseInsensitive()
            .appendPattern("uuMMMdd").toFormatter(Locale.US);
    private static final BigDecimal ONE = BigDecimal.ONE;
    private static final BigDecimal FEE_RATE = new BigDecimal("0.07");

    /**
     * Settled days a city needs before we let the model's own number carry more weight than the
     * market's, and before it may bet on long shots again. Two weeks of real misses.
     */
    static final int TRUST_DAYS = 14;
    /** How much of our chance is the model's (the rest is the market price) while a city is still learning. */
    static final double LEARNING_WEIGHT = 0.5;
    /** Same, once the city has TRUST_DAYS settled days. */
    static final double TRUSTED_WEIGHT = 0.75;
    /**
     * A side cheaper than this is a long shot: you're betting on the less likely outcome.
     * The first scoreboard showed the model badly overrating these (it said 10-40% and won 0 of 35).
     */
    static final double LONG_SHOT = 0.50;

    /**
     * A calibrated chance for one contract. The forecast high is centered on the
     * National Weather Service forecast (blended with the GFS ensemble mean) and
     * spread by the ensemble's own spread plus typical forecast error, so the model
     * can't claim near-certainty from 31 runs that all share the same blind spots.
     */
    static final class Estimate {
        final JSONObject market;
        final double probYes;
        final double low;
        final double high;
        final double mean;
        final double sigma;
        final double nwsHigh;
        final double ensembleMean;
        final int members;
        /** °F added for this city's recent forecast misses, and how many settled days that's from. */
        final double shift;
        final int shiftDays;

        Estimate(JSONObject market, double probYes, double low, double high, double mean, double sigma,
                 double nwsHigh, double ensembleMean, int members) {
            this(market, probYes, low, high, mean, sigma, nwsHigh, ensembleMean, members, 0, 0);
        }

        Estimate(JSONObject market, double probYes, double low, double high, double mean, double sigma,
                 double nwsHigh, double ensembleMean, int members, double shift, int shiftDays) {
            this.market = market;
            this.probYes = probYes;
            this.low = low;
            this.high = high;
            this.mean = mean;
            this.sigma = sigma;
            this.nwsHigh = nwsHigh;
            this.ensembleMean = ensembleMean;
            this.members = members;
            this.shift = shift;
            this.shiftDays = shiftDays;
        }

        Estimate withMarket(JSONObject current) {
            return new Estimate(current, probYes, low, high, mean, sigma, nwsHigh, ensembleMean, members, shift, shiftDays);
        }

        double probability(boolean buyYes) {
            return buyYes ? probYes : 1 - probYes;
        }

        double lower(boolean buyYes) { return buyYes ? low : 1 - high; }
        double upper(boolean buyYes) { return buyYes ? high : 1 - low; }

        BigDecimal cost(boolean buyYes) { return costAtAsk(market, buyYes); }

        double expectedValue(boolean buyYes) {
            BigDecimal cost = cost(buyYes);
            return cost == null ? Double.NEGATIVE_INFINITY : probability(buyYes) - cost.doubleValue();
        }

        boolean bestSideIsYes() { return expectedValue(true) >= expectedValue(false); }

        /** True while this city has too few settled days for us to trust the model much. */
        boolean learning() { return shiftDays < TRUST_DAYS; }

        /** Long shots are off until the city has TRUST_DAYS settled days. */
        boolean longShotPaused(boolean buyYes) {
            BigDecimal ask = KalshiClient.price(market, buyYes ? "yes_ask" : "no_ask");
            return ask != null && ask.doubleValue() < LONG_SHOT && learning();
        }

        boolean clearsStress(boolean buyYes) {
            BigDecimal cost = cost(buyYes);
            return cost != null && lower(buyYes) > cost.doubleValue();
        }

        /** One plain sentence on where the forecast sits. */
        String explain() {
            String center = String.format(Locale.US, "Forecast high about %.0f°F", mean);
            String sources = Double.isNaN(nwsHigh)
                    ? String.format(Locale.US, " (GFS ensemble average, %d runs)", members)
                    : String.format(Locale.US, " (NWS says %.0f°F, GFS ensemble %.0f°F)", nwsHigh, ensembleMean);
            String learned = shiftDays < WeatherBias.MIN_DAYS ? ""
                    : Math.abs(shift) < 0.05 ? String.format(Locale.US, " No adjustment needed: forecasts here have been on target lately (%d settled days).", shiftDays)
                    : String.format(Locale.US, " Includes a %+.1f°F fix because our forecasts here ran %s lately (%d settled days).",
                    shift, shift > 0 ? "cold" : "warm", shiftDays);
            String blend = learning()
                    ? String.format(Locale.US, " Still learning this city (%d of %d settled days), so the odds below are half model, half market price.", shiftDays, TRUST_DAYS)
                    : " The odds below are three-quarters model, one-quarter market price.";
            return center + sources + String.format(Locale.US, ", typically off by ±%.0f°F.", sigma) + learned + blend;
        }
    }

    static BigDecimal costAtAsk(JSONObject market, boolean buyYes) {
        BigDecimal price = KalshiClient.price(market, buyYes ? "yes_ask" : "no_ask");
        return price == null ? null : price.add(FEE_RATE.multiply(price).multiply(ONE.subtract(price))
                .setScale(2, RoundingMode.CEILING));
    }

    static City cityFor(JSONObject row) {
        for (City city : City.values()) {
            if (row.optString("ticker").startsWith(city.series + "-")) return city;
        }
        return null;
    }

    private static JSONObject fetch(City city) throws Exception {
        return KalshiClient.jsonFrom("https://ensemble-api.open-meteo.com/v1/ensemble?latitude=" + city.lat
                + "&longitude=" + city.lon + "&daily=temperature_2m_max&models=gfs_seamless"
                + "&temperature_unit=fahrenheit&forecast_days=3&timezone=" + city.zone.replace("/", "%2F"));
    }

    /** NWS daytime forecast highs by local date. Empty if weather.gov is unreachable. */
    static Map<LocalDate, Double> nwsHighs(City city) {
        Map<LocalDate, Double> highs = new HashMap<>();
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("Accept", "application/geo+json");
            JSONObject point = Http.getJson("https://api.weather.gov/points/" + city.lat + "," + city.lon, headers);
            String url = point.getJSONObject("properties").optString("forecast");
            if (!url.startsWith("https://api.weather.gov/")) return highs;
            JSONArray periods = Http.getJson(url, headers).getJSONObject("properties").getJSONArray("periods");
            for (int i = 0; i < periods.length(); i++) {
                JSONObject period = periods.getJSONObject(i);
                if (!period.optBoolean("isDaytime")) continue;
                double temp = period.optDouble("temperature", Double.NaN);
                if ("C".equals(period.optString("temperatureUnit"))) temp = temp * 9 / 5 + 32;
                String start = period.optString("startTime");
                if (start.length() >= 10 && !Double.isNaN(temp)) highs.put(LocalDate.parse(start.substring(0, 10)), temp);
            }
        } catch (Exception ignored) {
            // Fall back to the ensemble alone.
        }
        return highs;
    }

    static Estimate fetchEstimate(JSONObject row) throws Exception {
        City city = cityFor(row);
        return city == null ? null
                : estimate(row, fetch(city), nwsHighs(city), LocalDate.now(ZoneId.of(city.zone)), WeatherBias.shared);
    }

    static List<Estimate> scan(KalshiClient kalshi, City city) throws Exception {
        JSONArray contracts = kalshi.weather(city.series).getJSONArray("markets");
        JSONObject ensemble = fetch(city);
        Map<LocalDate, Double> nws = nwsHighs(city);
        List<Estimate> estimates = new ArrayList<>();
        LocalDate today = LocalDate.now(ZoneId.of(city.zone));
        WeatherBias.Book book = WeatherBias.shared;
        try {
            book.learn(city.series, kalshi.settled(city.series).optJSONArray("markets"), today);
        } catch (Exception ignored) {
            // No new settlements this time; use what we've learned so far.
        }
        for (int i = 0; i < contracts.length(); i++) {
            JSONObject row = contracts.optJSONObject(i);
            if (!Scanner.tradable(row)) continue;
            Estimate result = estimate(row, ensemble, nws, today, book);
            if (result != null) estimates.add(result);
        }
        estimates.sort((a, b) -> Double.compare(b.expectedValue(b.bestSideIsYes()),
                a.expectedValue(a.bestSideIsYes())));
        return estimates;
    }

    static Estimate estimate(JSONObject row, JSONObject ensemble, Map<LocalDate, Double> nws, LocalDate today) {
        return estimate(row, ensemble, nws, today, null);
    }

    /** Same, nudged by what {@code book} has learned about this city's misses (and saving today's forecast to it). */
    static Estimate estimate(JSONObject row, JSONObject ensemble, Map<LocalDate, Double> nws, LocalDate today,
                             WeatherBias.Book book) {
        City city = cityFor(row);
        if (city == null || !"binary".equals(row.optString("market_type"))
                || !"active".equals(row.optString("status"))
                || !city.zone.equals(ensemble.optString("timezone"))) return null;
        Matcher rule = RULE.matcher(row.optString("rules_primary"));
        if (!rule.matches() || !city.label.equalsIgnoreCase(rule.group(1))
                || !city.station.equalsIgnoreCase("CL" + rule.group(2))) return null;
        LocalDate day;
        int threshold, cap;
        try {
            day = LocalDate.parse(rule.group(3), RULE_DATE);
            threshold = Integer.parseInt(rule.group(5));
            cap = rule.group(6) == null ? threshold : Integer.parseInt(rule.group(6));
        } catch (RuntimeException ignored) {
            return null;
        }
        String op = rule.group(4).toLowerCase(Locale.ROOT);
        String strike = op.startsWith("greater") ? "greater" : op.startsWith("less") ? "less" : "between";
        boolean between = "between".equals(strike);
        String prefix = city.series + "-" + day.format(TICKER_DATE).toUpperCase(Locale.US) + "-";
        String ticker = row.optString("ticker");
        String expected = between ? "B" + BigDecimal.valueOf((long) threshold + cap)
                .divide(BigDecimal.valueOf(2)).stripTrailingZeros().toPlainString() : "T" + threshold;
        if (!day.isAfter(today) || !ticker.equals(prefix + expected) || cap < threshold
                || !strike.equals(row.optString("strike_type"))
                || (!"less".equals(strike) && row.optDouble("floor_strike") != threshold)
                || (!"greater".equals(strike) && row.optDouble("cap_strike") != cap)) return null;
        JSONObject daily = ensemble.optJSONObject("daily");
        JSONObject units = ensemble.optJSONObject("daily_units");
        if (daily == null || units == null) return null;
        JSONArray dates = daily.optJSONArray("time");
        if (dates == null) return null;
        int dayIndex = -1;
        for (int i = 0; i < dates.length(); i++) {
            if (day.toString().equals(dates.optString(i))) dayIndex = i;
        }
        if (dayIndex < 0) return null;
        int count = 0;
        double sum = 0, squares = 0;
        Iterator<String> fields = daily.keys();
        while (fields.hasNext()) {
            String key = fields.next();
            if (!key.matches("temperature_2m_max(?:_member[0-9]{2,3})?")
                    || !"°F".equals(units.optString(key))) continue;
            JSONArray field = daily.optJSONArray(key);
            double high = field == null ? Double.NaN : field.optDouble(dayIndex, Double.NaN);
            if (!Double.isFinite(high) || high < -100 || high > 155) continue;
            count++;
            sum += high;
            squares += high * high;
        }
        if (count < 25) return null;
        double ensembleMean = sum / count;
        double spread = Math.sqrt(Math.max(0, squares / count - ensembleMean * ensembleMean));
        Double official = nws == null ? null : nws.get(day);
        double nwsHigh = official == null ? Double.NaN : official;
        double raw = official == null ? ensembleMean : 0.65 * official + 0.35 * ensembleMean;
        long lead = java.time.temporal.ChronoUnit.DAYS.between(today, day);
        double typicalError = 2.3 + 0.6 * Math.max(0, lead - 1) + (official == null ? 0.7 : 0);
        WeatherBias.Correction fix = WeatherBias.Correction.NONE;
        if (book != null) {
            if (lead <= 2) book.recordForecast(city.series, day, raw);
            fix = book.correction(city.series, today);
            // Real misses bigger than our built-in guess? Trust the misses.
            if (Double.isFinite(fix.spread)) typicalError = Math.max(typicalError, fix.spread);
        }
        double mean = raw + fix.shift;
        double sigma = Math.sqrt(spread * spread + typicalError * typicalError);
        double center = chance(mean, sigma, threshold, cap, strike);
        double colder = chance(mean - 1, sigma, threshold, cap, strike);
        double warmer = chance(mean + 1, sigma, threshold, cap, strike);
        double low = Math.min(center, Math.min(colder, warmer));
        double high = Math.max(center, Math.max(colder, warmer));
        // Lean on the market until the model has a track record here: it has been overconfident.
        double market = marketYes(row);
        if (Double.isFinite(market)) {
            double w = fix.days >= TRUST_DAYS ? TRUSTED_WEIGHT : LEARNING_WEIGHT;
            center = w * center + (1 - w) * market;
            low = w * low + (1 - w) * market;
            high = w * high + (1 - w) * market;
        }
        return new Estimate(row, center, low, high, mean, sigma, nwsHigh, ensembleMean, count, fix.shift, fix.days);
    }

    /** The market's YES chance: middle of the bid and ask, or whatever price there is. NaN if none. */
    static double marketYes(JSONObject market) {
        BigDecimal bid = KalshiClient.price(market, "yes_bid");
        BigDecimal ask = KalshiClient.price(market, "yes_ask");
        if (ask == null) {
            BigDecimal noBid = KalshiClient.price(market, "no_bid");
            if (noBid != null) ask = BigDecimal.ONE.subtract(noBid);
        }
        if (bid == null) {
            BigDecimal noAsk = KalshiClient.price(market, "no_ask");
            if (noAsk != null) bid = BigDecimal.ONE.subtract(noAsk);
        }
        if (bid != null && ask != null && bid.signum() > 0) return (bid.doubleValue() + ask.doubleValue()) / 2;
        if (ask != null) return ask.doubleValue();
        BigDecimal last = KalshiClient.anyPrice(market, "last_price");
        return last == null || last.signum() <= 0 ? Double.NaN : last.doubleValue();
    }

    /** Chance the reported whole-degree high meets the rule, for a normal forecast error. */
    static double chance(double mean, double sigma, int threshold, int cap, String strike) {
        if ("greater".equals(strike)) return 1 - normal((threshold + 0.5 - mean) / sigma);
        if ("less".equals(strike)) return normal((threshold - 0.5 - mean) / sigma);
        return normal((cap + 0.5 - mean) / sigma) - normal((threshold - 0.5 - mean) / sigma);
    }

    /** Standard normal CDF (Abramowitz and Stegun 7.1.26). */
    static double normal(double z) {
        double t = 1 / (1 + 0.3275911 * Math.abs(z) / Math.sqrt(2));
        double erf = 1 - t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027
                + t * 1.061405429)))) * Math.exp(-z * z / 2);
        return z >= 0 ? (1 + erf) / 2 : (1 - erf) / 2;
    }
}
