package com.marketedge.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Device-local audit for native models, separate from optional simulated trades. */
final class ForecastHistory extends SQLiteOpenHelper {
    ForecastHistory(Context context) { super(context.getApplicationContext(), "weekly-history.db", null, 1); }

    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE observations(id INTEGER PRIMARY KEY, ticker TEXT, event TEXT, model TEXT,"
                + " at_ms INTEGER, close_ms INTEGER, p REAL, mid REAL, decision TEXT, market TEXT)");
        db.execSQL("CREATE INDEX first_seen ON observations(model,ticker,id)");
        db.execSQL("CREATE INDEX closing ON observations(close_ms,ticker)");
        db.execSQL("CREATE TABLE outcomes(ticker TEXT PRIMARY KEY, outcome TEXT, at_ms INTEGER)");
    }

    public void onUpgrade(SQLiteDatabase db, int from, int to) {
        throw new IllegalStateException("Missing history migration");
    }

    void append(JSONObject m, String model, double p, String decision) {
        if (!Scanner.viewable(m) || !(0 <= p && p <= 1)) return;
        BigDecimal bid = KalshiClient.price(m, "yes_bid"), ask = KalshiClient.price(m, "yes_ask");
        ContentValues row = new ContentValues();
        row.put("ticker", m.optString("ticker"));
        row.put("event", m.optString("event_ticker", m.optString("ticker")));
        row.put("model", model);
        row.put("at_ms", System.currentTimeMillis());
        row.put("close_ms", Scanner.closes(m).toEpochMilli());
        row.put("p", p);
        if (bid != null && ask != null && bid.compareTo(ask) <= 0)
            row.put("mid", (bid.doubleValue()+ask.doubleValue())/2);
        row.put("decision", decision);
        row.put("market", m.toString());
        getWritableDatabase().insertOrThrow("observations", null, row);
    }

    static void scan(Context context, Scanner.Result result) {
        try (ForecastHistory history = new ForecastHistory(context)) {
            Set<String> selected = new HashSet<>();
            for (Scanner.Opportunity o : result.opportunities)
                if (o.market != null && o.model == null && Scanner.current(o)) selected.add(o.market.optString("ticker"));
            SQLiteDatabase db = history.getWritableDatabase();
            db.beginTransaction();
            try {
                for (WeatherResearch.Estimate e : result.weather.values())
                    history.append(e.market, "Weather v1", e.probYes,
                            selected.contains(e.market.optString("ticker")) ? "selected" : "pass");
                for (JSONObject event : result.events) {
                    JSONArray rows = event.optJSONArray("markets");
                    for (int i=0; rows != null && i<rows.length(); i++) {
                        JSONObject m = rows.optJSONObject(i);
                        if (m == null) continue;
                        String key = m.optString("ticker");
                        Double p = result.econ.get(key);
                        if (p != null) history.append(m, "Gas v1", p, selected.contains(key) ? "selected" : "pass");
                    }
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        } catch (android.database.SQLException error) {
            android.util.Log.w("ForecastHistory", "Scan history unavailable");
        }
    }

    void pending(List<String> tickers) {
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT DISTINCT ticker FROM observations WHERE "
                + "close_ms <= ? AND ticker NOT IN (SELECT ticker FROM outcomes) ORDER BY RANDOM() LIMIT 40",
                new String[]{String.valueOf(System.currentTimeMillis())})) {
            while (rows.moveToNext()) if (!tickers.contains(rows.getString(0))) tickers.add(rows.getString(0));
        }
    }

    void grade(Map<String, JSONObject> markets) {
        SQLiteDatabase db = getWritableDatabase();
        for (Map.Entry<String, JSONObject> entry : markets.entrySet()) {
            JSONObject m = entry.getValue();
            String status = m.optString("status"), result = m.optString("result");
            if (("settled".equals(status) || "finalized".equals(status))
                    && ("yes".equals(result) || "no".equals(result) || "void".equals(result) || "scalar".equals(result)))
                db.execSQL("INSERT OR IGNORE INTO outcomes VALUES(?,?,?)",
                        new Object[]{entry.getKey(), result, System.currentTimeMillis()});
        }
    }

    String summary() {
        StringBuilder text = new StringBuilder("Local Brier scores · lower is better · includes passes");
        String query = "WITH first AS (SELECT MIN(id) id FROM observations WHERE mid IS NOT NULL GROUP BY model,ticker), "
                + "pairs AS (SELECT model,event,p,mid,CASE outcome WHEN 'yes' THEN 1.0 ELSE 0.0 END y "
                + "FROM first JOIN observations USING(id) JOIN outcomes USING(ticker) WHERE outcome IN ('yes','no')), "
                + "scores AS (SELECT model,event,AVG((p-y)*(p-y)) a,AVG((mid-y)*(mid-y)) b FROM pairs GROUP BY model,event) "
                + "SELECT model, COUNT(*), AVG(a), AVG(b) FROM scores GROUP BY model";
        try (Cursor rows = getReadableDatabase().rawQuery(query, null)) {
            if (rows.getCount() == 0) return text + "\nWaiting for matched settlements.";
            while (rows.moveToNext()) text.append(String.format(Locale.US, "\n%s · %d events · %.3f vs market %.3f",
                    rows.getString(0), rows.getInt(1), rows.getDouble(2), rows.getDouble(3)));
        }
        return text.toString();
    }
}
