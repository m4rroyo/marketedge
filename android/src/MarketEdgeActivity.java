package com.marketedge.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.SeekBar;
import android.widget.AdapterView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MarketEdgeActivity extends Activity {
    private static final String[] TAB_LABELS = {"Scanner", "Markets", "Watchlist", "Settings"};
    private static final String[] THEME_NAMES = {"Graphite", "Midnight blue", "Deep forest"};
    private static final int[][] COLORS = {
        {0xff101114, 0xff1a1c21, 0xffd3fa76},
        {0xff101622, 0xff192339, 0xffaacaff},
        {0xff101b16, 0xff1b2a23, 0xffa9e5cc}
    };
    private static final int TEXT = 0xfff3f3f3;
    private static final int MUTED = 0xffadb2bd;
    private static final int MATCH = -1;
    private static final int WRAP = -2;

    private final KalshiClient client = new KalshiClient();
    private final Map<String, WeatherResearch.Estimate> research = new HashMap<>();
    private String forecastFetched;
    private long forecastFetchedAt;
    private boolean showingResearch;
    private WeatherResearch.City selectedCity = WeatherResearch.City.NYC;
    private final List<JSONObject> discoveredEvents = new ArrayList<>();
    private String selectedCategory = "All";
    private JSONObject parentEvent;
    private final ExecutorService network = Executors.newFixedThreadPool(2);
    private SharedPreferences preferences;
    private FrameLayout body;
    private TextView header;
    private TextView status;
    private final Button[] tabs = new Button[TAB_LABELS.length];
    private LinearLayout content;
    private int tab;
    private int generation;
    private int[] colors;
    private String cursor = "";
    private boolean showingDetail;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("MarketEdgeNative", MODE_PRIVATE);
        if (state != null) tab = state.getInt("tab", 0);
        buildShell();
        showTab(tab);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("tab", tab);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        generation++;
        network.shutdownNow();
        super.onDestroy();
    }

    private void buildShell() {
        colors = COLORS[preferences.getInt("theme", 0)];
        LinearLayout root = stack();
        root.setBackgroundColor(colors[0]);
        getWindow().setStatusBarColor(colors[0]);
        getWindow().setNavigationBarColor(colors[1]);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 35) {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            }
            return insets;
        });

        LinearLayout toolbar = stack();
        toolbar.setPadding(dp(20), dp(12), dp(20), dp(10));
        header = label("MarketEdge", 24, TEXT);
        header.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        toolbar.addView(header);
        status = label("Kalshi market data", 12, colors[2]);
        toolbar.addView(status);
        root.addView(toolbar);
        body = new FrameLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(MATCH, 0, 1));

        LinearLayout navigation = new LinearLayout(this);
        navigation.setBackgroundColor(colors[1]);
        navigation.setPadding(dp(4), dp(4), dp(4), dp(4));
        for (int i = 0; i < tabs.length; i++) {
            final int index = i;
            Button button = button(TAB_LABELS[i], () -> showTab(index));
            button.setPadding(0, 0, 0, 0);
            button.setMinWidth(0);
            button.setTextSize(12);
            tabs[i] = button;
            navigation.addView(button, new LinearLayout.LayoutParams(0, dp(52), 1));
        }
        root.addView(navigation, new LinearLayout.LayoutParams(MATCH, WRAP));
        setContentView(root);
        root.requestApplyInsets();
    }

    private int dp(int value) {
        return (int) (getResources().getDisplayMetrics().density * value + .5f);
    }

    private LinearLayout stack() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView label(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(size);
        view.setLineSpacing(dp(3), 1);
        return view;
    }

    private Button button(String label, Runnable action) {
        Button view = new Button(this);
        view.setAllCaps(false);
        view.setText(label);
        view.setTextColor(colors[2]);
        view.setBackgroundTintList(ColorStateList.valueOf(colors[1]));
        view.setOnClickListener(v -> action.run());
        return view;
    }

    private void panel(String title, String description) {
        TextView name = label(title, 19, TEXT);
        name.setPadding(0, dp(12), 0, dp(5));
        content.addView(name);
        if (!description.isEmpty()) {
            TextView copy = label(description, 14, MUTED);
            copy.setPadding(0, 0, 0, dp(10));
            content.addView(copy);
        }
    }

    private void screen(String title) {
        generation++;
        body.removeAllViews();
        header.setText(title);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        content = stack();
        content.setPadding(dp(18), dp(6), dp(18), dp(14));
        scroll.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        body.addView(scroll, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private void showTab(int next) {
        tab = next;
        showingDetail = false;
        showingResearch = false;
        for (int i = 0; i < tabs.length; i++) {
            tabs[i].setSelected(i == tab);
            tabs[i].setTextColor(i == tab ? colors[2] : MUTED);
            tabs[i].setBackgroundTintList(ColorStateList.valueOf(i == tab ? colors[0] : colors[1]));
        }
        if (tab == 2) showWatchlist();
        else if (tab == 3) showSettings();
        else if (tab == 0) showScanner();
        else showMarkets();
    }

    private <T> void request(Callable<T> work, Consumer<T> success, Consumer<Exception> failure) {
        int id = generation;
        network.submit(() -> {
            try {
                T result = work.call();
                runOnUiThread(() -> { if (generation == id) success.accept(result); });
            } catch (Exception error) {
                runOnUiThread(() -> { if (generation == id) failure.accept(error); });
            }
        });
    }

    private String[] spreadOptions = {"Tight · 3¢ or less", "Balanced · 6¢ or less", "Broad · 10¢ or less"};
    private int spreadChoice = 1;
    private ScanResult lastScan;
    private String lastScanTime;

    private void showScanner() {
        screen("MarketEdge");
        status.setText("Kalshi opportunity scanner");
        panel("Our weather odds", "Compare an independent forecast with the price of buying YES or NO.");
        WeatherResearch.City[] cities = WeatherResearch.City.values();
        String[] cityNames = new String[cities.length];
        for (int i = 0; i < cities.length; i++) cityNames[i] = cities[i].label;
        Spinner cityChoice = select(cityNames);
        cityChoice.setSelection(selectedCity.ordinal());
        cityChoice.setContentDescription("Forecast city");
        content.addView(cityChoice, new LinearLayout.LayoutParams(MATCH, dp(48)));
        Button researchButton = button("Find weather opportunities", () -> {
            selectedCity = cities[cityChoice.getSelectedItemPosition()];
            showWeatherResearch();
        });
        researchButton.setTextColor(colors[0]);
        researchButton.setBackgroundTintList(ColorStateList.valueOf(colors[2]));
        content.addView(researchButton, new LinearLayout.LayoutParams(MATCH, dp(56)));
        panel("Review market prices",
                "Compare live buy and sell quotes. A tight spread can make a contract easier to enter, but it cannot tell you who will win.");
        Spinner choice = select(spreadOptions);
        choice.setSelection(spreadChoice);
        choice.setContentDescription("Maximum bid–ask spread");
        content.addView(choice, new LinearLayout.LayoutParams(MATCH, dp(52)));
        Button scan = button("Scan live markets", () -> {
            spreadChoice = choice.getSelectedItemPosition();
            showScanResults(spreadChoice);
        });
        scan.setTextColor(colors[0]);
        scan.setBackgroundTintList(ColorStateList.valueOf(colors[2]));
        content.addView(scan, new LinearLayout.LayoutParams(MATCH, dp(56)));
        content.addView(button("How to read the scanner", () -> new AlertDialog.Builder(this)
                .setTitle("What the scanner measures")
                .setMessage("The bid is the best listed price to sell. The ask is the best listed price to buy. "
                        + "The difference is the spread. This scan ranks narrower YES spreads first.\n\n"
                        + "A match is a market to review. Without an independent forecast, MarketEdge cannot tell "
                        + "whether its price represents a good bet.")
                .setPositiveButton("Got it", null).show()));
    }

    private void showWeatherResearch() {
        showingResearch = true;
        screen(selectedCity.label + " weather");
        status.setText("Fetching Kalshi rules and GFS ensemble…");
        content.addView(button("Back to scanner", () -> showTab(0)));
        request(() -> WeatherResearch.scan(client, selectedCity), estimates -> {
            research.clear();
            forecastFetched = timeNow();
            forecastFetchedAt = android.os.SystemClock.elapsedRealtime();
            for (WeatherResearch.Estimate estimate : estimates) {
                research.put(estimate.market.optString("ticker"), estimate);
            }
            renderWeatherResearch(estimates);
        }, error -> {
            status.setText("Forecast unavailable");
            panel("Could not load independent odds", "Kalshi or Open-Meteo was unavailable. Try again when you have a connection.");
            content.addView(button("Retry forecast", this::showWeatherResearch));
        });
    }

    private void renderWeatherResearch(List<WeatherResearch.Estimate> estimates) {
        status.setText("Data retrieved " + forecastFetched);
        panel("Model estimates", "GFS forecasts via Open-Meteo for future daily-high contracts. "
                + "Each estimate counts the runs that satisfy the contract. An estimate is uncalibrated, and runs can share errors.");
        if (estimates.isEmpty()) {
            panel("No supported contracts right now", "The model needs a future daily-high contract with matching station rules and at least 25 forecast members.");
        }
        for (WeatherResearch.Estimate estimate : estimates) {
            panel(estimate.market.optString("title"), decision(estimate));
            content.addView(button("See odds and trade math", () -> showDetail(estimate.market)));
        }
    }

    private static String decision(WeatherResearch.Estimate estimate) {
        boolean yes = estimate.bestSideIsYes();
        if (!estimate.clearsStress(yes) && estimate.clearsStress(!yes)) yes = !yes;
        if (estimate.clearsStress(yes)) {
            return "Lean " + (yes ? "YES" : "NO") + " · " + percent(estimate.probability(yes))
                    + " model odds. The estimate clears the fee-inclusive price across the ±1°F scenarios.";
        }
        if (estimate.expectedValue(yes) > 0) {
            return "Pass for now · " + (yes ? "YES" : "NO")
                    + " has a model edge at this price, but a 1°F shift can erase it.";
        }
        return "Pass for now · Neither quoted side clears break-even in this model.";
    }

    private void showOdds(WeatherResearch.Estimate estimate, boolean yes, LinearLayout target) {
        String side = yes ? "Buy YES" : "Buy NO";
        BigDecimal cost = estimate.cost(yes);
        double odds = estimate.probability(yes);
        int hits = yes ? estimate.yes : estimate.members - estimate.yes;
        target.addView(label(side + " · " + percent(odds) + " model win estimate", 16, TEXT));
        target.addView(graph(new float[]{(float) estimate.lower(yes), (float) estimate.upper(yes), (float) odds},
                side + " forecast sensitivity from " + percent(estimate.lower(yes)) + " to "
                        + percent(estimate.upper(yes))), new LinearLayout.LayoutParams(MATCH, dp(26)));
        target.addView(label(hits + " of " + estimate.members + " runs · ±1°F sensitivity "
                + percent(estimate.lower(yes)) + " to " + percent(estimate.upper(yes)), 13, MUTED));
        if (cost == null) {
            target.addView(label("Executable ask unavailable", 13, MUTED));
        } else {
            target.addView(label("Break-even " + percent(cost.doubleValue()) + " · Expected net "
                    + signedDollars(estimate.expectedValue(yes)) + " per contract", 13, colors[2]));
            if (cost.compareTo(BigDecimal.ONE) < 0) {
                target.addView(label("Model chance of profit " + percent(odds)
                        + (estimate.clearsStress(yes) ? " · Positive across ±1°F scenarios" : ""), 13, MUTED));
            } else {
                target.addView(label("No positive payout at this fee-inclusive price", 13, MUTED));
            }
        }
    }

    private static String percent(double value) {
        return String.format(Locale.US, "%.0f%%", value * 100);
    }

    private static String signedDollars(double value) {
        return (value < 0 ? "−" : "+") + dollars(BigDecimal.valueOf(Math.abs(value)));
    }

    private static BigDecimal spread(JSONObject row) {
        BigDecimal ask = KalshiClient.price(row, "yes_ask");
        BigDecimal bid = KalshiClient.price(row, "yes_bid");
        return ask == null || bid == null || ask.compareTo(bid) < 0 ? null : ask.subtract(bid);
    }

    private static final class ScanResult {
        int checked;
        final List<JSONObject> matches = new ArrayList<>();
    }

    private ScanResult scanMarkets(BigDecimal ceiling, boolean combos) throws Exception {
        String position = "";
        ScanResult result = new ScanResult();
        for (int page = 0; page < 3; page++) {
            JSONObject response = client.markets(position, combos, 40);
            JSONArray rows = response.getJSONArray("markets");
            for (int index = 0; index < rows.length(); index++) {
                JSONObject row = rows.optJSONObject(index);
                if (row == null || row.optString("ticker").isEmpty()) continue;
                result.checked++;
                BigDecimal width = spread(row);
                if (width != null && width.compareTo(ceiling) <= 0) result.matches.add(row);
            }
            String next = response.optString("cursor", "");
            if (next.isEmpty() || next.equals(position)) break;
            position = next;
        }
        result.matches.sort(Comparator.comparing(MarketEdgeActivity::spread));
        return result;
    }

    private void showScanResults(int filter) {
        screen("Scan results");
        status.setText("Checking live Kalshi prices…");
        content.addView(button("Change scan filter", this::showScanner));
        BigDecimal ceiling = BigDecimal.valueOf(new int[]{3, 6, 10}[filter], 2);
        boolean combos = preferences.getBoolean("combos", false);
        request(() -> scanMarkets(ceiling, combos), result -> {
            lastScan = result;
            lastScanTime = timeNow();
            renderScan(result, ceiling);
        }, error -> {
            status.setText("Scan unavailable");
            panel("Could not finish the scan", "Check your internet connection and try again.");
            content.addView(button("Retry scan", () -> showScanResults(filter)));
        });
    }

    private void renderScan(ScanResult result, BigDecimal ceiling) {
            status.setText("Scanned at " + lastScanTime);
            panel(result.matches.size() + " of " + result.checked + " matched",
                    "YES spread of " + cents(ceiling) + " or less. Up to six matches, ranked by spread.");
            if (result.checked > 0) {
                content.addView(graph(new float[]{0f, (float) result.matches.size() / result.checked},
                        "Share of markets meeting the spread filter"), new LinearLayout.LayoutParams(MATCH, dp(26)));
            }
            if (result.matches.isEmpty()) {
                panel("Try a broader filter", "Some markets have no executable quote on one or both sides.");
            } else {
                panel("Review candidates", "Tap a market to inspect its rules and see a trade scenario. These matches have no independent forecast.");
                for (int i = 0; i < Math.min(6, result.matches.size()); i++) rowCard(result.matches.get(i), true);
            }
    }

    private void returnFromDetail() {
        if (tab == 1 && parentEvent != null && !header.getText().toString().equals(parentEvent.optString("category", "Market event"))) {
            showEvent(parentEvent);
        } else if (tab == 0 && showingResearch && !research.isEmpty()) {
            showingDetail = false;
            screen(selectedCity.label + " weather");
            content.addView(button("Back to scanner", () -> showTab(0)));
            List<WeatherResearch.Estimate> estimates = new ArrayList<>(research.values());
            estimates.sort((a, b) -> Double.compare(b.expectedValue(b.bestSideIsYes()),
                    a.expectedValue(a.bestSideIsYes())));
            renderWeatherResearch(estimates);
        } else if (tab == 0 && lastScan != null) {
            showingDetail = false;
            screen("Scan results");
            content.addView(button("Change scan filter", this::showScanner));
            renderScan(lastScan, BigDecimal.valueOf(new int[]{3, 6, 10}[spreadChoice], 2));
        } else {
            showTab(tab);
        }
    }

    private void showMarkets() {
        parentEvent = null;
        screen("Explore");
        status.setText("Kalshi events by category");
        panel("Find an event", "Browse categories, then compare contracts that settle on the same event.");
        EditText ticker = edit("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        ticker.setHint("Jump to a Kalshi ticker");
        ticker.setContentDescription("Kalshi ticker");
        content.addView(ticker);
        content.addView(button("Find market", () -> {
            String value = ticker.getText().toString().trim().toUpperCase(Locale.ROOT);
            if (!value.matches("[A-Z0-9_.-]{1,150}")) {
                ticker.setError("Enter a valid market ticker");
                return;
            }
            hideKeyboard(ticker);
            status.setText("Looking up " + value + "…");
            request(() -> client.market(value), this::showDetail,
                    error -> status.setText("Market lookup failed. Check the ticker and your connection."));
        }));
        LinearLayout results = stack();
        content.addView(results);
        if (!discoveredEvents.isEmpty()) {
            renderCategories(results);
            return;
        }
        results.addView(label("Loading open events…", 14, MUTED));
        request(() -> loadEventPages(""), page -> {
            discoveredEvents.clear();
            discoveredEvents.addAll(page.events);
            cursor = page.cursor;
            renderCategories(results);
        }, error -> {
            results.removeAllViews();
            results.addView(label("The event feed is unavailable.", 14, MUTED));
            results.addView(button("Retry", this::showMarkets));
        });
    }

    private static final class EventPage {
        final List<JSONObject> events = new ArrayList<>();
        String cursor;
    }

    private EventPage loadEventPages(String from) throws Exception {
        EventPage result = new EventPage();
        result.cursor = from;
        for (int batch = 0; batch < 2; batch++) {
            JSONObject payload = client.events(result.cursor);
            JSONArray rows = payload.getJSONArray("events");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject event = rows.optJSONObject(i);
                if (event != null && !event.optString("event_ticker").isEmpty()) result.events.add(event);
            }
            String next = payload.optString("cursor", "");
            if (next.isEmpty() || next.equals(result.cursor)) {
                result.cursor = "";
                break;
            }
            result.cursor = next;
        }
        return result;
    }

    private void renderCategories(LinearLayout target) {
        target.removeAllViews();
        Set<String> categories = new LinkedHashSet<>();
        categories.add("All");
        for (JSONObject event : discoveredEvents) {
            if (!event.optString("category").isEmpty()) categories.add(event.optString("category"));
        }
        HorizontalScrollView strip = new HorizontalScrollView(this);
        strip.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        for (String category : categories) {
            Button chip = button(category, () -> {
                selectedCategory = category;
                exploreMore = 0;
                renderCategories(target);
            });
            if (category.equals(selectedCategory)) {
                chip.setTextColor(colors[0]);
                chip.setBackgroundTintList(ColorStateList.valueOf(colors[2]));
            }
            chips.addView(chip);
        }
        strip.addView(chips);
        target.addView(strip);
        TextView heading = label(selectedCategory.equals("All") ? "Open events" : selectedCategory, 21, TEXT);
        heading.setPadding(0, dp(10), 0, dp(8));
        target.addView(heading);
        int shown = 0, matches = 0;
        for (JSONObject event : discoveredEvents) {
            if (!selectedCategory.equals("All") && !selectedCategory.equals(event.optString("category"))) continue;
            if (++matches <= 8 + exploreMore) {
                eventCard(target, event);
                shown++;
            }
        }
        if (shown == 0) target.addView(label("No loaded events in this category.", 14, MUTED));
        if (matches > shown) {
            target.addView(button("Show 8 more events", () -> {
                exploreMore += 8;
                renderCategories(target);
            }));
        }
        if (!cursor.isEmpty()) {
            Button more = button("Load more from Kalshi", () -> {});
            more.setOnClickListener(view -> {
                more.setEnabled(false);
                request(() -> loadEventPages(cursor), page -> {
                    discoveredEvents.addAll(page.events);
                    cursor = page.cursor;
                    exploreMore += 8;
                    renderCategories(target);
                }, error -> {
                    more.setEnabled(true);
                    status.setText("Could not load another event page");
                });
            });
            target.addView(more);
        }
    }

    private int exploreMore;

    private void eventCard(LinearLayout target, JSONObject event) {
        LinearLayout card = stack();
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(colors[1]);
        shape.setCornerRadius(dp(18));
        card.setBackground(shape);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setFocusable(true);
        card.setOnClickListener(view -> showEvent(event));
        TextView badge = label(event.optString("category", "Kalshi event"), 12, colors[2]);
        badge.setPadding(0, 0, 0, dp(8));
        card.addView(badge);
        card.addView(label(event.optString("title"), 19, TEXT));
        TextView subtitle = label(event.optString("sub_title").isEmpty()
                ? "Compare contracts" : event.optString("sub_title") + "  ·  Compare contracts", 13, MUTED);
        subtitle.setPadding(0, dp(8), 0, 0);
        card.addView(subtitle);
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(MATCH, WRAP);
        space.bottomMargin = dp(10);
        target.addView(card, space);
    }

    private void showEvent(JSONObject event) {
        parentEvent = event;
        showingDetail = true;
        screen(event.optString("category", "Market event"));
        status.setText("Loading event contracts…");
        content.addView(button("Back to categories", () -> showTab(1)));
        panel(event.optString("title"), event.optString("sub_title"));
        request(() -> client.event(event.optString("event_ticker")), loaded -> {
            JSONArray outcomes = loaded.optJSONArray("markets");
            status.setText("Event quotes checked " + timeNow());
            if (outcomes == null || outcomes.length() == 0) {
                panel("No contracts available", "Try another event.");
                return;
            }
            panel("Compare contracts", "The prices below are the latest asks. Open a contract for an odds and price comparison.");
            renderOutcomes(outcomes, 0);
        }, error -> {
            panel("Could not open event", "Kalshi did not return the event outcomes.");
            content.addView(button("Retry", () -> showEvent(event)));
        });
    }

    private void renderOutcomes(JSONArray outcomes, int start) {
        int end = Math.min(start + 8, outcomes.length());
        for (int i = start; i < end; i++) {
            JSONObject row = outcomes.optJSONObject(i);
            if (row != null) rowCard(row, false);
        }
        if (end < outcomes.length()) {
            Button more = button("Show more contracts", () -> {});
            more.setOnClickListener(view -> {
                content.removeView(more);
                renderOutcomes(outcomes, end);
            });
            content.addView(more);
        }
    }

    private View graph(float[] marks, String description) {
        View chart = new View(this) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                float width = getWidth();
                float middle = getHeight() / 2f;
                float pad = dp(5);
                float span = Math.max(0, width - 2 * pad);
                paint.setColor(MUTED);
                paint.setAlpha(65);
                canvas.drawRoundRect(pad, middle - dp(3), width - pad, middle + dp(3), dp(3), dp(3), paint);
                paint.setColor(colors[2]);
                paint.setStrokeWidth(dp(4));
                if (marks.length > 1) {
                    canvas.drawLine(pad + span * marks[0], middle, pad + span * marks[1], middle, paint);
                }
                for (float mark : marks) canvas.drawCircle(pad + span * mark, middle, dp(4), paint);
            }
        };
        chart.setContentDescription(description);
        chart.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        return chart;
    }

    private void rowCard(JSONObject row, boolean scanner) {
        LinearLayout card = stack();
        GradientDrawable tile = new GradientDrawable();
        tile.setColor(colors[1]);
        tile.setCornerRadius(dp(14));
        card.setBackground(tile);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setFocusable(true);
        card.setOnClickListener(view -> showDetail(row));
        card.addView(label(tab == 1 && parentEvent != null ? row.optString("yes_sub_title", row.optString("title")) : row.optString("title", row.optString("ticker")), 16, TEXT));
        TextView quote = label("YES ask " + cents(KalshiClient.price(row, "yes_ask"))
                + "    NO ask " + cents(KalshiClient.price(row, "no_ask"))
                + (scanner ? "    Spread " + cents(spread(row)) : ""), 13, colors[2]);
        quote.setPadding(0, dp(8), 0, 0);
        card.addView(quote);
        BigDecimal bid = KalshiClient.price(row, "yes_bid");
        BigDecimal ask = KalshiClient.price(row, "yes_ask");
        if ((scanner || parentEvent != null) && bid != null && ask != null && bid.compareTo(ask) <= 0) {
            card.addView(graph(new float[]{bid.floatValue(), ask.floatValue()},
                    "YES bid " + cents(bid) + ", ask " + cents(ask) + " on a zero to one dollar scale"),
                    new LinearLayout.LayoutParams(MATCH, dp(20)));
        }
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(MATCH, WRAP);
        space.bottomMargin = dp(8);
        content.addView(card, space);
    }

    private JSONObject savedMarkets() {
        try {
            return new JSONObject(preferences.getString("watchlist", "{}"));
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    private void showWatchlist() {
        screen("Watchlist");
        status.setText("Saved quotes · open a market to refresh");
        JSONObject saved = savedMarkets();
        panel("Saved markets", saved.length() == 0 ? "Open a market and tap Watch to save it." :
                "Open any saved market to request a fresh quote.");
        saved.keys().forEachRemaining(ticker -> {
            JSONObject row = saved.optJSONObject(ticker);
            if (row != null) rowCard(row, false);
        });
    }

    private void showDetail(JSONObject selected) {
        showingDetail = true;
        screen("Market detail");
        status.setText("Refreshing quote and depth…");
        String ticker = selected.optString("ticker");
        content.addView(button("Back", this::returnFromDetail));
        panel(selected.optString("title", ticker), ticker);
        Button watch = button(savedMarkets().has(ticker) ? "Remove from watchlist" : "Watch", () -> {
            JSONObject saved = savedMarkets();
            if (saved.has(ticker)) saved.remove(ticker);
            else {
                try { saved.put(ticker, selected); }
                catch (Exception ignored) { return; }
            }
            preferences.edit().putString("watchlist", saved.toString()).apply();
            showDetail(selected);
        });
        content.addView(watch);
        request(() -> client.market(ticker), row -> {
            status.setText("Quote checked " + timeNow());
            panel("MarketEdge verdict", "");
            TextView verdict = label("Checking for a matching independent model…", 17, colors[2]);
            content.addView(verdict);
            panel("Live prices", "YES ask " + cents(KalshiClient.price(row, "yes_ask"))
                    + "    NO ask " + cents(KalshiClient.price(row, "no_ask")));
            boolean tradable = "active".equals(row.optString("status")) && "binary".equals(row.optString("market_type"));
            if (!tradable) {
                verdict.setText("Pass · This contract is closed or does not have a supported binary payout.");
                settlementRules(row);
                return;
            }
            LinearLayout oddsBox = stack();
            content.addView(oddsBox);
            manualOdds(row);
            WeatherResearch.Estimate cached = research.get(ticker);
            boolean fresh = android.os.SystemClock.elapsedRealtime() - forecastFetchedAt < 30 * 60 * 1000L;
            boolean matching = cached != null
                    && row.optString("rules_primary").equals(cached.market.optString("rules_primary"))
                    && row.optString("rules_secondary").equals(cached.market.optString("rules_secondary"));
            if (fresh && matching) {
                displayDecision(row, cached.withMarket(row), verdict, oddsBox);
            } else if (WeatherResearch.cityFor(row) != null) {
                request(() -> WeatherResearch.fetchEstimate(row), estimate -> displayDecision(row, estimate, verdict, oddsBox),
                        error -> verdict.setText("Pass · Independent weather data could not be loaded."));
            } else {
                displayDecision(row, null, verdict, oddsBox);
            }
            settlementRules(row);
        }, error -> {
            status.setText("Quote unavailable");
            panel("Could not refresh this contract", "It may have closed or Kalshi may be temporarily unavailable.");
            content.addView(button("Retry", () -> showDetail(selected)));
        });
    }

    private void displayDecision(JSONObject row, WeatherResearch.Estimate estimate, TextView verdict, LinearLayout target) {
        if (estimate == null) {
            verdict.setText("Pass · No independent forecast covers this contract yet.");
        } else {
            verdict.setText(decision(estimate));
            target.addView(label("GFS via Open-Meteo · Uncalibrated model estimates", 13, MUTED));
            showOdds(estimate, true, target);
            showOdds(estimate, false, target);
        }
        Button calculate = button("Load order book and calculator", () -> {});
        calculate.setOnClickListener(view -> {
            calculate.setEnabled(false);
            calculate.setText("Loading visible depth…");
            request(() -> client.book(row.optString("ticker")), book -> {
                target.removeView(calculate);
                calculator(book, estimate);
            }, error -> {
                calculate.setText("Retry loading depth");
                calculate.setEnabled(true);
                status.setText("Kalshi order book unavailable");
            });
        });
        target.addView(calculate);
    }

    private void manualOdds(JSONObject row) {
        panel("Test your own odds", "Enter the chance you think YES will win. The result uses your assumption and the current ask with estimated fees.");
        EditText probability = edit("", InputType.TYPE_CLASS_NUMBER);
        probability.setHint("Your YES chance (0–100%)");
        probability.setContentDescription("Your estimated YES probability");
        TextView comparison = label("", 14, MUTED);
        content.addView(probability);
        content.addView(button("Compare YES and NO", () -> {
            try {
                int yes = Integer.parseInt(probability.getText().toString());
                if (yes < 0 || yes > 100) throw new NumberFormatException();
                hideKeyboard(probability);
                comparison.setText(scenario(row, true, yes / 100.0) + "\n" + scenario(row, false, (100 - yes) / 100.0));
            } catch (NumberFormatException ignored) {
                probability.setError("Enter a whole percent from 0 to 100");
            }
        }));
        content.addView(comparison);
    }

    private static String scenario(JSONObject row, boolean yes, double chance) {
        BigDecimal cost = WeatherResearch.costAtAsk(row, yes);
        String side = yes ? "YES" : "NO";
        if (cost == null) return side + " · No executable ask";
        double edge = chance - cost.doubleValue();
        return side + " · Your odds " + percent(chance) + " · Break-even " + percent(cost.doubleValue())
                + " · Estimated net " + signedDollars(edge) + " per contract";
    }

    private void settlementRules(JSONObject row) {
        panel("Settlement rules", row.optString("rules_primary", "Unavailable")
                + "\n" + row.optString("rules_secondary", ""));
    }

    private void calculator(JSONObject book, WeatherResearch.Estimate estimate) {
        panel("Trade calculator", "Planning cash " + dollars(cash()) + " · Hypothetical entry");
        Spinner side = select(new String[]{"Buy YES", "Buy NO"});
        content.addView(side);
        EditText number = edit("10", InputType.TYPE_CLASS_NUMBER);
        number.setHint("Contracts");
        number.setContentDescription("Contracts");
        content.addView(number);
        TextView result = label("", 15, TEXT);
        LinearLayout visual = stack();
        Runnable recalculate = () -> {
            int quantity;
            try { quantity = Integer.parseInt(number.getText().toString()); }
            catch (NumberFormatException ignored) { quantity = 0; }
            List<KalshiClient.Level> offers = KalshiClient.offers(book, side.getSelectedItemPosition() == 0);
            KalshiClient.Quote quote = KalshiClient.estimate(offers, quantity);
            visual.removeAllViews();
            if (quote == null) {
                result.setText("Enter a whole quantity supported by the visible order book.");
                return;
            }
            BigDecimal kept = cash().subtract(quote.cost);
            BigDecimal profit = BigDecimal.valueOf(quantity).subtract(quote.cost);
            if (kept.signum() >= 0 && cash().signum() > 0) {
                float riskShare = quote.cost.divide(cash(), 5, RoundingMode.HALF_UP).floatValue();
                visual.addView(label("Cash exposed  " + dollars(quote.cost) + " of " + dollars(cash()), 13, colors[2]));
                visual.addView(graph(new float[]{0f, riskShare}, "Share of cash at risk"),
                        new LinearLayout.LayoutParams(MATCH, dp(24)));
            }
            boolean buyingYes = side.getSelectedItemPosition() == 0;
            String model = estimate == null ? "" : "\nModel chance of profit  "
                    + percent(profit.signum() > 0 ? estimate.probability(buyingYes) : 0)
                    + "\nModel expected net  " + signedDollars(quantity * estimate.probability(buyingYes)
                            - quote.cost.doubleValue());
            result.setText("Estimated fees  " + dollars(quote.fees)
                    + "\nMaximum loss  " + dollars(quote.cost)
                    + "\nMaximum gain  " + dollars(profit)
                    + (kept.signum() < 0 ? "\nThis quantity exceeds your planning cash."
                    : "\nCash kept aside  " + dollars(kept)
                    + "\nBalance if it loses  " + dollars(kept)
                    + "\nBalance if it wins  " + dollars(cash().add(profit))) + model);
        };
        SeekBar quantitySlider = new SeekBar(this);
        quantitySlider.setContentDescription("Quantity within planning cash");
        Runnable updateSlider = () -> {
            List<KalshiClient.Level> offers = KalshiClient.offers(book, side.getSelectedItemPosition() == 0);
            int affordable = KalshiClient.affordable(offers, cash());
            quantitySlider.setMax(affordable);
            quantitySlider.setEnabled(affordable > 0);
            try { quantitySlider.setProgress(Integer.parseInt(number.getText().toString())); }
            catch (NumberFormatException ignored) { quantitySlider.setProgress(0); }
        };
        quantitySlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar view, int progress, boolean fromUser) {
                if (fromUser) {
                    number.setText(String.valueOf(Math.max(1, progress)));
                    recalculate.run();
                }
            }
            public void onStartTrackingTouch(SeekBar view) {}
            public void onStopTrackingTouch(SeekBar view) {}
        });
        side.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> parent, View view, int index, long id) {
                updateSlider.run();
                recalculate.run();
            }
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        content.addView(quantitySlider);
        content.addView(button("Calculate typed quantity", () -> {
            hideKeyboard(number);
            updateSlider.run();
            recalculate.run();
        }));
        content.addView(button("Use maximum affordable quantity", () -> {
            List<KalshiClient.Level> offers = KalshiClient.offers(book, side.getSelectedItemPosition() == 0);
            number.setText(String.valueOf(KalshiClient.affordable(offers, cash())));
            updateSlider.run();
            recalculate.run();
        }));
        content.addView(visual);
        content.addView(result);
        recalculate.run();
    }

    private void showSettings() {
        screen("Settings");
        status.setText("Preferences saved on this device");
        panel("Planning cash", "Set the amount used by the trade calculator.");
        EditText amount = edit(cash().toPlainString(), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        amount.setContentDescription("Planning cash in USD");
        content.addView(amount);
        TextView saved = label("", 13, colors[2]);
        content.addView(button("Save cash amount", () -> {
            try {
                BigDecimal value = new BigDecimal(amount.getText().toString()).setScale(2, RoundingMode.UNNECESSARY);
                if (value.signum() < 0 || value.compareTo(new BigDecimal("1000000")) > 0) throw new ArithmeticException();
                preferences.edit().putString("cash", value.toPlainString()).apply();
                hideKeyboard(amount);
                saved.setText("Planning cash saved.");
            } catch (IllegalArgumentException | ArithmeticException ignored) {
                saved.setText("Enter an amount from $0 to $1,000,000 with up to two decimals.");
            }
        }));
        content.addView(saved);
        panel("Appearance", "");
        Spinner themes = select(THEME_NAMES);
        themes.setSelection(preferences.getInt("theme", 0));
        content.addView(themes);
        content.addView(button("Apply theme", () -> {
            preferences.edit().putInt("theme", themes.getSelectedItemPosition()).apply();
            buildShell();
            showTab(3);
        }));
        panel("Market feed", "Kalshi public data. No account or API key is required.");
        Switch combos = new Switch(this);
        combos.setText("Include combination markets");
        combos.setTextColor(TEXT);
        combos.setChecked(preferences.getBoolean("combos", false));
        combos.setPadding(0, dp(12), 0, dp(12));
        combos.setOnCheckedChangeListener((view, enabled) -> {
            preferences.edit().putBoolean("combos", enabled).apply();
            cursor = "";
        });
        content.addView(combos);
    }

    private void hideKeyboard(View view) {
        InputMethodManager keyboard = getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(view.getWindowToken(), 0);
    }

    private Spinner select(String[] items) {
        Spinner view = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        view.setAdapter(adapter);
        view.setMinimumHeight(dp(48));
        return view;
    }

    private EditText edit(String value, int inputType) {
        EditText field = new EditText(this);
        field.setSingleLine();
        field.setInputType(inputType);
        field.setText(value);
        field.setTextColor(TEXT);
        return field;
    }

    private BigDecimal cash() {
        return new BigDecimal(preferences.getString("cash", "1000.00"));
    }

    private static String cents(BigDecimal price) {
        return price == null ? "—" : price.movePointRight(2).stripTrailingZeros().toPlainString() + "¢";
    }

    private static String dollars(BigDecimal price) {
        return NumberFormat.getCurrencyInstance(Locale.US).format(price);
    }

    private static String timeNow() {
        return LocalTime.now().format(DateTimeFormatter.ofPattern("h:mm a", Locale.US));
    }

    @Override public void onBackPressed() {
        if (showingDetail) returnFromDetail();
        else if (tab != 0) showTab(0);
        else super.onBackPressed();
    }
}
