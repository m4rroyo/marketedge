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
import java.util.List;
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

    static final class Estimate {
        final JSONObject market;
        final int yes;
        final int members;
        final double low;
        final double high;
        final double minimum;
        final double maximum;

        Estimate(JSONObject market, int yes, int members, double low, double high,
                 double minimum, double maximum) {
            this.market = market;
            this.yes = yes;
            this.members = members;
            this.low = low;
            this.high = high;
            this.minimum = minimum;
            this.maximum = maximum;
        }

        Estimate withMarket(JSONObject current) {
            return new Estimate(current, yes, members, low, high, minimum, maximum);
        }

        double probability(boolean buyYes) {
            return (double) (buyYes ? yes : members - yes) / members;
        }

        double lower(boolean buyYes) { return buyYes ? low : 1 - high; }
        double upper(boolean buyYes) { return buyYes ? high : 1 - low; }

        BigDecimal cost(boolean buyYes) { return costAtAsk(market, buyYes); }

        double expectedValue(boolean buyYes) {
            BigDecimal cost = cost(buyYes);
            return cost == null ? Double.NEGATIVE_INFINITY : probability(buyYes) - cost.doubleValue();
        }

        boolean bestSideIsYes() { return expectedValue(true) >= expectedValue(false); }

        boolean clearsStress(boolean buyYes) {
            BigDecimal cost = cost(buyYes);
            return cost != null && lower(buyYes) > cost.doubleValue();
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

    static Estimate fetchEstimate(JSONObject row) throws Exception {
        City city = cityFor(row);
        return city == null ? null : estimate(row, fetch(city), LocalDate.now(ZoneId.of(city.zone)));
    }

    static List<Estimate> scan(KalshiClient kalshi, City city) throws Exception {
        JSONArray contracts = kalshi.weather(city.series).getJSONArray("markets");
        JSONObject ensemble = fetch(city);
        List<Estimate> estimates = new ArrayList<>();
        LocalDate today = LocalDate.now(ZoneId.of(city.zone));
        for (int i = 0; i < contracts.length(); i++) {
            JSONObject row = contracts.optJSONObject(i);
            if (row == null) continue;
            Estimate result = estimate(row, ensemble, today);
            if (result != null) estimates.add(result);
        }
        estimates.sort((a, b) -> Double.compare(b.expectedValue(b.bestSideIsYes()),
                a.expectedValue(a.bestSideIsYes())));
        return estimates;
    }

    static Estimate estimate(JSONObject row, JSONObject ensemble, LocalDate today) {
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
        int count = 0, yes = 0, cooler = 0, warmer = 0;
        double minimum = Double.POSITIVE_INFINITY, maximum = Double.NEGATIVE_INFINITY;
        Iterator<String> fields = daily.keys();
        while (fields.hasNext()) {
            String key = fields.next();
            if (!key.matches("temperature_2m_max(?:_member[0-9]{2,3})?")
                    || !"°F".equals(units.optString(key))) continue;
            JSONArray field = daily.optJSONArray(key);
            double high = field == null ? Double.NaN : field.optDouble(dayIndex, Double.NaN);
            if (!Double.isFinite(high) || high < -100 || high > 155) continue;
            count++;
            minimum = Math.min(minimum, high);
            maximum = Math.max(maximum, high);
            if (passes(high, threshold, cap, strike)) yes++;
            if (passes(high - 1, threshold, cap, strike)) cooler++;
            if (passes(high + 1, threshold, cap, strike)) warmer++;
        }
        if (count < 25) return null;
        return new Estimate(row, yes, count, (double) Math.min(yes, Math.min(cooler, warmer)) / count,
                (double) Math.max(yes, Math.max(cooler, warmer)) / count, minimum, maximum);
    }

    private static boolean passes(double high, int threshold, int cap, String strike) {
        long rounded = Math.round(high);
        if ("greater".equals(strike)) return rounded > threshold;
        if ("less".equals(strike)) return rounded < threshold;
        return rounded >= threshold && rounded <= cap;
    }
}
