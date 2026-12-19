package com.marketedge.app;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Shared paper-trading plumbing for the app screens and the hourly background job. */
final class PaperRunner {
    private PaperRunner() {}

    static final Object LOCK = new Object();
    static final int JOB_ID = 4242;
    private static final String BETS = "paper.bets";

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("MarketEdgeNative", Context.MODE_PRIVATE);
    }

    static List<JSONObject> bets(Context context) {
        synchronized (LOCK) {
            return PaperBook.read(prefs(context).getString(BETS, ""));
        }
    }

    static double stake(Context context) {
        return prefs(context).getFloat("paper.stake", 20f);
    }

    /** The AI's saved YES chance for a market, if it was researched in the last 3 days. */
    static Double aiYes(SharedPreferences prefs, String ticker) {
        String stored = prefs.getString("ai." + ticker, null);
        if (stored == null) return null;
        try {
            ClaudeResearch.Result result = ClaudeResearch.Result.fromJson(new JSONObject(stored));
            if (result.at < System.currentTimeMillis() - 3 * 24 * 3600_000L) return null;
            return Double.isNaN(result.probabilityYes) ? null : result.probabilityYes;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Logs each pick as a paper bet, skipping ones already open. Returns how many were added. */
    static int logPicks(Context context, List<Scanner.Opportunity> picks) {
        if (!prefs(context).getBoolean("paper.on", true)) return 0;
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            List<JSONObject> bets = PaperBook.read(prefs.getString(BETS, ""));
            double stake = stake(context);
            long now = System.currentTimeMillis();
            int added = 0;
            for (Scanner.Opportunity o : picks) {
                if (o.kind == Scanner.Kind.FREE_MONEY) {
                    if (o.sets <= 0 || o.legs == null || o.legs.stream().anyMatch(m -> !Scanner.tradable(m))) continue;
                } else if (o.kind == Scanner.Kind.AI) {
                    // AI picks stay on the scoreboard so AI vs no-AI can be compared; priced at the listed ask.
                    if (!Scanner.viewable(o.market)) continue;
                } else if (!Scanner.current(o) || o.verifiedQuantity <= 0 || o.verifiedCost > stake) continue;
                Double ai = o.market == null ? null : aiYes(prefs, o.market.optString("ticker"));
                JSONObject bet = PaperBook.fromOpportunity(o, stake, ai, now);
                if (bet == null || PaperBook.alreadyOpen(bets, bet)) continue;
                bets.add(bet);
                added++;
            }
            if (added > 0) prefs.edit().putString(BETS, PaperBook.write(bets)).apply();
            return added;
        }
    }

    static void add(Context context, JSONObject bet) {
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            List<JSONObject> bets = PaperBook.read(prefs.getString(BETS, ""));
            bets.add(bet);
            prefs.edit().putString(BETS, PaperBook.write(bets)).apply();
        }
    }

    static void clear(Context context) {
        synchronized (LOCK) {
            prefs(context).edit().remove(BETS).apply();
        }
    }

    /** Looks up results for bets whose markets have closed. Network call: run off the main thread. */
    static int settle(Context context, KalshiClient client) {
        List<String> tickers = new ArrayList<>(PaperBook.pendingTickers(bets(context), Instant.now()));
        try (ForecastHistory history = new ForecastHistory(context)) { history.pending(tickers); }
        catch (android.database.SQLException ignored) { /* still grade paper trades */ }
        Map<String, JSONObject> markets = new HashMap<>();
        for (String ticker : tickers) {
            try { markets.put(ticker, client.market(ticker)); } catch (Exception ignored) { /* try next time */ }
        }
        prefs(context).edit().putLong("paper.lastCheck", System.currentTimeMillis()).apply();
        if (markets.isEmpty()) return 0;
        try (ForecastHistory history = new ForecastHistory(context)) { history.grade(markets); }
        catch (android.database.SQLException ignored) { /* retry next check */ }
        synchronized (LOCK) {
            SharedPreferences prefs = prefs(context);
            List<JSONObject> bets = PaperBook.read(prefs.getString(BETS, ""));
            long now = System.currentTimeMillis();
            int settled = 0;
            for (JSONObject bet : bets) if (PaperBook.settle(bet, markets, now)) settled++;
            if (settled > 0) prefs.edit().putString(BETS, PaperBook.write(bets)).apply();
            return settled;
        }
    }

    /** What the hourly job does: grade closed bets, and scan for new picks every couple of hours. */
    static void backgroundRun(Context context) {
        KalshiClient client = new KalshiClient();
        settle(context, client);
        SharedPreferences prefs = prefs(context);
        if (!prefs.getBoolean("paper.on", true)) return;
        long last = prefs.getLong("paper.lastScan", 0);
        if (System.currentTimeMillis() - last < 110 * 60_000L) return;
        try {
            Scanner.Settings settings = new Scanner.Settings();
            settings.maxDays = Math.min(7, prefs.getInt("scan.days", 7));
            settings.budget = stake(context);
            settings.feed = prefs.getString("weekly.feed", "");
            settings.includeWeather = prefs.getBoolean("scan.weather", true);
            settings.skip = Scanner.skipSet(prefs.getString("scan.skip", "Crypto"));
            loadGas(new Vault(prefs), settings);
            loadWeatherBias(prefs);
            Scanner.Result result = Scanner.scan(client, settings, message -> {});
            ForecastHistory.scan(context, result);
            saveWeatherBias(prefs);
            List<Scanner.Opportunity> picks = new ArrayList<>(result.opportunities);
            for (JSONObject event : result.events) {
                JSONArray markets = event.optJSONArray("markets");
                for (int i = 0; markets != null && i < markets.length(); i++) {
                    JSONObject market = markets.optJSONObject(i);
                    if (market == null || aiYes(prefs, market.optString("ticker")) == null) continue;
                    try {
                        ClaudeResearch.Result research = ClaudeResearch.Result.fromJson(
                                new JSONObject(prefs.getString("ai." + market.optString("ticker"), "{}")));
                        Scanner.Opportunity pick = Scanner.fromResearch(market, research);
                        if (pick != null) {
                            pick.event = event;
                            picks.add(pick);
                        }
                    } catch (Exception ignored) { /* skip */ }
                }
            }
            logPicks(context, picks);
            prefs.edit().putLong("paper.lastScan", System.currentTimeMillis()).apply();
        } catch (Exception ignored) {
            // No connection or Kalshi hiccup: try again next hour.
        }
    }

    /** Loads what the weather model has learned about each city's misses, once per app process. */
    static void loadWeatherBias(SharedPreferences prefs) {
        synchronized (WeatherBias.class) {
            if (WeatherBias.loaded) return;
            WeatherBias.shared = WeatherBias.Book.parse(prefs.getString("wx.bias", ""));
            WeatherBias.loaded = true;
        }
    }

    static void saveWeatherBias(SharedPreferences prefs) {
        String stored = WeatherBias.shared.toString();
        if (!stored.isEmpty()) prefs.edit().putString("wx.bias", stored).apply();
    }

    /** Fills in the weekly gas prices for the gas model, if there's a key for them. Never throws. */
    static void loadGas(Vault vault, Scanner.Settings settings) {
        try {
            if (settings.skip.contains("Economics") && settings.skip.contains("Financials")) return;
            if (!vault.has(Vault.EIA) && !vault.has(Vault.FRED)) return;
            EconData.Series gas = EconData.fetch(EconData.Topic.GAS, vault);
            settings.gasDates = gas.dates;
            settings.gasValues = gas.values;
        } catch (Exception ignored) {
            // No gas model this run.
        }
    }

    /** Hourly, on any network, surviving reboots. Safe to call every launch. */
    static void schedule(Context context) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) return;
        boolean on = prefs(context).getBoolean("paper.on", true);
        if (!on) {
            scheduler.cancel(JOB_ID);
            return;
        }
        if (scheduler.getPendingJob(JOB_ID) != null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, PaperJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(60 * 60_000L, 15 * 60_000L)
                .setPersisted(true)
                .build();
        scheduler.schedule(job);
    }
}
