package com.marketedge.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Pulls the official numbers behind econ markets (gas, inflation, jobs, rates) using the user's keys. */
final class EconData {
    enum Topic {
        GAS("US regular gas price", "$/gal", "GASREGW", false, new String[]{"gas price", "gasoline", "gas prices"}),
        CPI("CPI inflation, month over month", "%", "CPIAUCSL", true, new String[]{"cpi", "inflation"}),
        UNEMPLOYMENT("Unemployment rate", "%", "UNRATE", false, new String[]{"unemployment", "jobless rate"}),
        PAYROLLS("Jobs added (payrolls)", "K", "PAYEMS", true, new String[]{"payroll", "jobs report", "jobs added"}),
        FED("Fed funds target (upper)", "%", "DFEDTARU", false, new String[]{"fed ", "fomc", "federal reserve", "rate cut", "rate hike", "fed funds"}),
        GDP("Real GDP growth (annualized)", "%", "A191RL1Q225SBEA", false, new String[]{"gdp"}),
        MORTGAGE("30-year mortgage rate", "%", "MORTGAGE30US", false, new String[]{"mortgage"});

        final String name, unit, fredSeries;
        final boolean change;
        final String[] words;

        Topic(String name, String unit, String fredSeries, boolean change, String[] words) {
            this.name = name;
            this.unit = unit;
            this.fredSeries = fredSeries;
            this.change = change;
            this.words = words;
        }
    }

    static final class Series {
        Topic topic;
        String source;
        final List<String> dates = new ArrayList<>();
        final List<Double> values = new ArrayList<>();

        String format(double value) {
            if (topic.unit.equals("$/gal")) return String.format(Locale.US, "$%.3f", value);
            if (topic.unit.equals("K")) return String.format(Locale.US, "%+,.0fK", value);
            if (topic.change) return String.format(Locale.US, "%+.2f%%", value);
            return String.format(Locale.US, "%.2f%%", value);
        }
    }

    static Topic topicFor(JSONObject market, JSONObject event) {
        String text = (market.optString("title") + " " + (event == null ? "" : event.optString("title")) + " "
                + market.optString("rules_primary")).toLowerCase(Locale.ROOT);
        for (Topic topic : Topic.values()) {
            for (String word : topic.words) if (text.contains(word)) return topic;
        }
        return null;
    }

    /** Oldest-first values, already turned into changes for CPI and payrolls. */
    static Series fetch(Topic topic, Vault vault) throws Exception {
        String fred = vault.get(Vault.FRED);
        if (topic == Topic.GAS && vault.get(Vault.EIA) != null) return eiaGas(vault.get(Vault.EIA));
        if (fred != null) return fred(topic, fred);
        if (topic == Topic.CPI || topic == Topic.UNEMPLOYMENT) return bls(topic, vault.get(Vault.BLS));
        throw new IllegalStateException("Add a FRED key in Settings to see this data.");
    }

    private static Series fred(Topic topic, String key) throws Exception {
        JSONObject json = Http.getJson("https://api.stlouisfed.org/fred/series/observations?series_id="
                + topic.fredSeries + "&api_key=" + enc(key) + "&file_type=json&sort_order=desc&limit=14", null);
        JSONArray rows = json.getJSONArray("observations");
        List<String> dates = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            try {
                values.add(Double.parseDouble(row.optString("value")));
                dates.add(row.optString("date"));
            } catch (NumberFormatException ignored) {
                // FRED uses "." for missing values.
            }
        }
        return build(topic, "FRED (St. Louis Fed)", dates, values);
    }

    private static Series eiaGas(String key) throws Exception {
        String url = "https://api.eia.gov/v2/petroleum/pri/gnd/data/?api_key=" + enc(key)
                + "&frequency=weekly&data%5B0%5D=value&facets%5Bseries%5D%5B%5D=EMM_EPMR_PTE_NUS_DPG"
                + "&sort%5B0%5D%5Bcolumn%5D=period&sort%5B0%5D%5Bdirection%5D=desc&length=12";
        JSONArray rows = Http.getJson(url, null).getJSONObject("response").getJSONArray("data");
        List<String> dates = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            try {
                values.add(Double.parseDouble(row.optString("value")));
                dates.add(row.optString("period"));
            } catch (NumberFormatException ignored) {
                // Skip blanks.
            }
        }
        return build(Topic.GAS, "EIA weekly retail price", dates, values);
    }

    private static Series bls(Topic topic, String key) throws Exception {
        String id = topic == Topic.CPI ? "CUSR0000SA0" : "LNS14000000";
        JSONObject body = new JSONObject().put("seriesid", new JSONArray().put(id));
        if (key != null) body.put("registrationkey", key);
        JSONObject json = Http.postJson("https://api.bls.gov/publicAPI/v2/timeseries/data/", null, body, 30000);
        JSONArray rows = json.getJSONObject("Results").getJSONArray("series").getJSONObject(0).getJSONArray("data");
        List<String> dates = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        for (int i = 0; i < rows.length() && dates.size() < 14; i++) {
            JSONObject row = rows.getJSONObject(i);
            if (!row.optString("period").startsWith("M") || row.optString("period").equals("M13")) continue;
            try {
                values.add(Double.parseDouble(row.optString("value")));
                dates.add(row.optString("year") + "-" + row.optString("period").substring(1));
            } catch (NumberFormatException ignored) {
                // Skip blanks.
            }
        }
        return build(topic, "BLS", dates, values);
    }

    /** Takes newest-first observations and returns oldest-first, as changes where the topic wants them. */
    private static Series build(Topic topic, String source, List<String> dates, List<Double> values) {
        Collections.reverse(dates);
        Collections.reverse(values);
        Series series = new Series();
        series.topic = topic;
        series.source = source;
        if (!topic.change) {
            series.dates.addAll(dates);
            series.values.addAll(values);
        } else {
            for (int i = 1; i < values.size(); i++) {
                double previous = values.get(i - 1), now = values.get(i);
                series.dates.add(dates.get(i));
                series.values.add(topic == Topic.CPI ? (now / previous - 1) * 100 : now - previous);
            }
        }
        while (series.values.size() > 12) {
            series.values.remove(0);
            series.dates.remove(0);
        }
        if (series.values.isEmpty()) throw new IllegalStateException("No recent data came back.");
        return series;
    }

    /** Makes one small request to confirm a key works. */
    static String test(String source, String key) throws Exception {
        switch (source) {
            case Vault.FRED:
                return "Works. Latest unemployment rate: " + last(fred(Topic.UNEMPLOYMENT, key));
            case Vault.EIA:
                return "Works. Latest US gas price: " + last(eiaGas(key));
            case Vault.BLS:
                return "Works. Latest unemployment rate: " + last(bls(Topic.UNEMPLOYMENT, key));
            default:
                return "Saved.";
        }
    }

    private static String last(Series series) {
        int end = series.values.size() - 1;
        return series.format(series.values.get(end)) + " (" + series.dates.get(end) + ")";
    }

    private static String enc(String value) throws Exception {
        return URLEncoder.encode(value, "UTF-8");
    }
}
