package com.marketedge.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MarketEdgeActivity extends Activity {
    private static final String[] TABS = {"Explore", "Edges", "Scoreboard", "Watchlist", "Settings"};
    private static final String[] TAB_ICONS = {"ic_explore", "ic_bolt", "ic_chart", "ic_star", "ic_settings"};
    private static final int MATCH = Ui.MATCH;
    private static final int WRAP = Ui.WRAP;

    private Ui ui;
    private final KalshiClient client = new KalshiClient();
    private final ExecutorService network = Executors.newFixedThreadPool(3);
    private final ExecutorService background = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences preferences;
    private Vault vault;

    private FrameLayout body;
    private final LinearLayout[] navItems = new LinearLayout[TABS.length];
    private int tab;
    private int generation;
    private Runnable current;
    private final Deque<Runnable> history = new ArrayDeque<>();

    // Explore state
    private final List<JSONObject> events = new ArrayList<>();
    private String eventsCursor = "";
    private boolean eventsLoaded;
    private String category = "For you";
    private String query = "";
    private int exploreShown = 15;

    // Scanner state
    private Scanner.Result lastScan;
    private boolean scanning;
    private String scanStatus = "";
    private Runnable scanListener;
    private volatile Scanner.Settings activeScan;
    private String edgeFilter = "All";
    private final Map<String, WeatherResearch.Estimate> weather = new HashMap<>();
    private final Map<String, ClaudeResearch.Result> aiCache = new HashMap<>();
    private final Map<String, Double> econ = new HashMap<>();

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ui = new Ui(this);
        preferences = getSharedPreferences("MarketEdgeNative", MODE_PRIVATE);
        vault = new Vault(preferences);
        PaperRunner.loadWeatherBias(preferences);
        buildShell();
        try { PaperRunner.schedule(this); } catch (RuntimeException ignored) { /* background grading off */ }
        showTab(state == null ? 0 : state.getInt("tab", 0));
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("tab", tab);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        generation++;
        network.shutdownNow();
        background.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- shell & navigation

    private void buildShell() {
        LinearLayout root = ui.column();
        root.setBackgroundColor(Ui.SURFACE);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 35) {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            }
            return insets;
        });
        body = new FrameLayout(this);
        body.setBackgroundColor(Ui.BG);
        root.addView(body, new LinearLayout.LayoutParams(MATCH, 0, 1));
        root.addView(ui.divider());
        LinearLayout nav = ui.row();
        nav.setBackgroundColor(Ui.SURFACE);
        nav.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(8));
        for (int i = 0; i < TABS.length; i++) {
            final int index = i;
            LinearLayout item = ui.column();
            item.setGravity(Gravity.CENTER);
            item.addView(ui.plainIcon(TAB_ICONS[i], Ui.MUTED, 24));
            TextView label = ui.strong(TABS[i], 12, Ui.MUTED);
            label.setGravity(Gravity.CENTER);
            item.addView(label);
            ui.clickable(item, ui.shape(Ui.SURFACE, 16, 0), () -> showTab(index));
            item.setContentDescription(TABS[i]);
            navItems[i] = item;
            nav.addView(item, new LinearLayout.LayoutParams(0, ui.dp(56), 1));
        }
        root.addView(nav, ui.fill());
        setContentView(root);
        root.requestApplyInsets();
    }

    private void showTab(int next) {
        tab = next;
        history.clear();
        for (int i = 0; i < navItems.length; i++) {
            int color = i == tab ? Ui.INK : Ui.MUTED;
            ((ImageView) navItems[i].getChildAt(0)).setImageTintList(ColorStateList.valueOf(color));
            ((TextView) navItems[i].getChildAt(1)).setTextColor(color);
        }
        if (tab == 0) show(this::showExplore);
        else if (tab == 1) show(this::showEdges);
        else if (tab == 2) show(this::showScoreboard);
        else if (tab == 3) show(this::showWatchlist);
        else show(this::showSettings);
    }

    private void show(Runnable screen) {
        current = screen;
        screen.run();
    }

    private void open(Runnable screen) {
        if (current != null) history.push(current);
        show(screen);
    }

    private void goBack() {
        if (!history.isEmpty()) show(history.pop());
        else if (tab != 0) showTab(0);
        else finish();
    }

    @Override public void onBackPressed() {
        goBack();
    }

    /** Clears the body and returns a scrolling column for the new screen. */
    private LinearLayout page(int background) {
        generation++;
        scanListener = null;
        body.removeAllViews();
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(background);
        LinearLayout content = ui.column();
        content.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28));
        scroll.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        body.addView(scroll, new FrameLayout.LayoutParams(MATCH, MATCH));
        return content;
    }

    private LinearLayout backBar(LinearLayout content, View right) {
        LinearLayout bar = ui.row();
        bar.addView(ui.roundIcon("ic_back", "Back", this::goBack));
        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
        if (right != null) bar.addView(right);
        content.addView(bar, ui.fillWithGap(14));
        return bar;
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

    private void toast(String message) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
    }

    // ---------------------------------------------------------------- explore

    private void showExplore() {
        LinearLayout content = page(Ui.BG);
        content.setPadding(0, 0, 0, ui.dp(28));
        LinearLayout top = ui.column();
        top.setBackgroundColor(Ui.SURFACE);
        top.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0);
        LinearLayout brand = ui.row();
        ImageView logo = new ImageView(this);
        logo.setImageDrawable(ui.icon("logo"));
        brand.addView(logo, new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28)));
        TextView name = ui.headline("MarketEdge", 23);
        name.setPadding(ui.dp(8), 0, 0, 0);
        brand.addView(name, ui.weight());
        brand.addView(ui.roundIcon("ic_refresh", "Reload markets", () -> {
            events.clear();
            eventsCursor = "";
            eventsLoaded = false;
            closingLoadedDays = 0;
            show(this::showExplore);
        }));
        top.addView(brand, ui.fillWithGap(12));

        LinearLayout search = ui.row();
        search.setBackground(ui.shape(Ui.SOFT, 23, 0));
        search.setPadding(ui.dp(14), 0, ui.dp(10), 0);
        search.addView(ui.plainIcon("ic_search", Ui.MUTED, 18));
        EditText field = new EditText(this);
        field.setHint("Search markets, like \"gas prices\"");
        field.setText(query);
        field.setSingleLine();
        field.setBackground(null);
        field.setTextSize(16);
        field.setTextColor(Ui.INK);
        field.setHintTextColor(Ui.MUTED);
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        field.setContentDescription("Search markets");
        search.addView(field, ui.weight());
        top.addView(search, new LinearLayout.LayoutParams(MATCH, ui.dp(46)));

        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout tabs = ui.row();
        tabs.setGravity(Gravity.BOTTOM);
        tabScroll.addView(tabs);
        top.addView(tabScroll, ui.margins(MATCH, WRAP, 0, 8, 0, 0));
        content.addView(top, ui.fill());
        content.addView(ui.divider());

        LinearLayout edges = ui.column();
        content.addView(edges, ui.margins(MATCH, WRAP, 0, 18, 0, 0));
        LinearLayout list = ui.column();
        list.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        content.addView(list, ui.fill());

        Runnable render = () -> {
            renderCategoryTabs(tabs, this::refreshExploreList);
            renderExploreList(list);
        };
        exploreListRenderer = () -> renderExploreList(list);
        exploreTabsRenderer = () -> renderCategoryTabs(tabs, this::refreshExploreList);
        field.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable s) {
                query = s.toString().trim();
                exploreShown = 15;
                renderExploreList(list);
            }
        });
        field.setOnEditorActionListener((view, action, event) -> {
            String value = field.getText().toString().trim().toUpperCase(Locale.ROOT);
            hideKeyboard(field);
            if (value.matches("[A-Z0-9_.-]{4,150}") && value.contains("-") && countMatches() == 0) {
                request(() -> client.market(value), market -> open(() -> showMarket(market, null)),
                        error -> toast("No market with ticker " + value));
            }
            return true;
        });

        renderEdgeCarousel(edges);
        if (eventsLoaded || !events.isEmpty()) {
            render.run();
        } else {
            list.addView(loadingRow("Loading open markets…"));
            int window = closeWindow();
            request(() -> {
                EventPage page = loadEventPages(eventsCursor, 2);
                if (window > 0) page.events.addAll(closingEvents(page.events, window));
                return page;
            }, page -> {
                events.addAll(page.events);
                eventsCursor = page.cursor;
                eventsLoaded = true;
                closingLoadedDays = Math.max(closingLoadedDays, window);
                render.run();
            }, error -> {
                list.removeAllViews();
                list.addView(errorCard("Couldn't reach Kalshi", "Check your internet connection and try again.",
                        () -> show(this::showExplore)));
            });
        }
    }

    private Runnable exploreListRenderer;
    private Runnable exploreTabsRenderer;

    private void refreshExploreList() {
        if (exploreTabsRenderer != null) exploreTabsRenderer.run();
        if (exploreListRenderer != null) exploreListRenderer.run();
    }

    private static final class EventPage {
        final List<JSONObject> events = new ArrayList<>();
        String cursor = "";
    }

    private EventPage loadEventPages(String from, int pages) throws Exception {
        EventPage result = new EventPage();
        result.cursor = from;
        for (int i = 0; i < pages; i++) {
            JSONObject payload = client.eventsWithMarkets(result.cursor, 200);
            JSONArray rows = payload.optJSONArray("events");
            for (int j = 0; rows != null && j < rows.length(); j++) {
                JSONObject event = rows.optJSONObject(j);
                if (Scanner.eligibleEvent(event)) result.events.add(event);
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

    private void renderCategoryTabs(LinearLayout tabs, Runnable changed) {
        tabs.removeAllViews();
        Map<String, Integer> counts = new HashMap<>();
        for (JSONObject event : events) {
            String name = event.optString("category");
            if (!name.isEmpty()) counts.put(name, counts.getOrDefault(name, 0) + 1);
        }
        List<String> names = new ArrayList<>(counts.keySet());
        names.sort((a, b) -> counts.get(b) - counts.get(a));
        names.add(0, "For you");
        for (String name : names) {
            boolean selected = name.equals(category);
            LinearLayout item = ui.column();
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView label = ui.strong(name, 15, selected ? Ui.INK : Ui.MUTED);
            label.setPadding(0, ui.dp(8), 0, ui.dp(10));
            item.addView(label);
            View underline = new View(this);
            underline.setBackgroundColor(selected ? Ui.INK : Ui.SURFACE);
            item.addView(underline, new LinearLayout.LayoutParams(MATCH, ui.dp(3)));
            ui.clickable(item, ui.shape(Ui.SURFACE, 0, 0), () -> {
                category = name;
                exploreShown = 15;
                changed.run();
            });
            tabs.addView(item, ui.margins(WRAP, WRAP, 0, 0, 22, 0));
        }
    }

    private int countMatches() {
        int matches = 0;
        for (JSONObject event : events) if (matchesExplore(event)) matches++;
        return matches;
    }

    private int closingLoadedDays = 0;

    /** Day window and category chips for the scan, saved as you tap. */
    private void scanOptions(LinearLayout target) {
        target.removeAllViews();
        target.addView(ui.strong("Closes within", 14, Ui.INK), ui.fillWithGap(6));
        HorizontalScrollView dayScroll = new HorizontalScrollView(this);
        dayScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout days = ui.row();
        dayScroll.addView(days);
        int chosen = Math.min(7, preferences.getInt("scan.days", 7));
        for (int d : new int[]{1, 3, 7}) {
            days.addView(ui.chip(d == 1 ? "1 day" : d + " days", d == chosen, () -> {
                preferences.edit().putInt("scan.days", d).apply();
                scanOptions(target);
            }));
        }
        target.addView(dayScroll, ui.fillWithGap(10));
        target.addView(ui.strong("Categories (dark = scanned)", 14, Ui.INK), ui.fillWithGap(6));
        HorizontalScrollView catScroll = new HorizontalScrollView(this);
        catScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout cats = ui.row();
        catScroll.addView(cats);
        java.util.Set<String> skip = Scanner.skipSet(preferences.getString("scan.skip", "Crypto"));
        for (String name : Scanner.CATEGORIES) {
            String shortName = name.equals("Climate and Weather") ? "Weather" : name.equals("Science and Technology") ? "Sci & Tech" : name;
            cats.addView(ui.chip(shortName, !skip.contains(name), () -> {
                java.util.Set<String> now = Scanner.skipSet(preferences.getString("scan.skip", "Crypto"));
                if (!now.remove(name)) now.add(name);
                preferences.edit().putString("scan.skip", Scanner.skipString(now)).apply();
                scanOptions(target);
            }));
        }
        target.addView(catScroll, ui.fill());
    }

    /** Every event with a market closing within the window that isn't loaded yet. */
    private List<JSONObject> closingEvents(List<JSONObject> have, int days) throws Exception {
        java.util.Set<String> known = new java.util.HashSet<>();
        for (JSONObject event : have) known.add(event.optString("event_ticker"));
        Instant now = Instant.now();
        int id = generation;
        return client.eventsClosingBetween(now, now.plus(Duration.ofDays(days)), known, 8, 200,
                System.currentTimeMillis() + 45_000, () -> generation != id,
                Scanner.skipSet(preferences.getString("scan.skip", "Crypto")), message -> {});
    }

    private int closeWindow() {
        return preferences.getInt("explore.window", 30);
    }

    /** The soonest close among an event's open markets. */
    private Instant earliestClose(JSONObject event) {
        Instant best = null;
        for (JSONObject market : activeMarkets(event)) {
            Instant close = Scanner.closes(market);
            if (close != null && (best == null || close.isBefore(best))) best = close;
        }
        return best;
    }

    private boolean matchesExplore(JSONObject event) {
        if (!"For you".equals(category) && !category.equals(event.optString("category"))) return false;
        int window = closeWindow();
        if (window > 0) {
            Instant close = earliestClose(event);
            if (close == null || close.isAfter(Instant.now().plus(Duration.ofDays(window)))) return false;
        }
        if (query.isEmpty()) return true;
        String needle = query.toLowerCase(Locale.ROOT);
        String haystack = (event.optString("title") + " " + event.optString("sub_title") + " "
                + event.optString("category") + " " + event.optString("event_ticker")).toLowerCase(Locale.ROOT);
        if (haystack.contains(needle)) return true;
        JSONArray markets = event.optJSONArray("markets");
        for (int i = 0; markets != null && i < markets.length(); i++) {
            JSONObject market = markets.optJSONObject(i);
            if (market != null && Scanner.label(market).toLowerCase(Locale.ROOT).contains(needle)) return true;
        }
        return false;
    }

    private static double eventVolume(JSONObject event) {
        double total = 0;
        JSONArray markets = event.optJSONArray("markets");
        for (int i = 0; markets != null && i < markets.length(); i++) {
            JSONObject market = markets.optJSONObject(i);
            if (market != null) total += KalshiClient.count(market, "volume_24h") + KalshiClient.count(market, "volume") * 0.05;
        }
        return total;
    }

    private void renderExploreList(LinearLayout list) {
        list.removeAllViews();
        List<JSONObject> matches = new ArrayList<>();
        for (JSONObject event : events) if (matchesExplore(event)) matches.add(event);
        Map<JSONObject, Double> volume = new HashMap<>();
        for (JSONObject event : matches) volume.put(event, eventVolume(event));
        matches.sort((a, b) -> Double.compare(volume.get(b), volume.get(a)));
        TextView heading = ui.headline(query.isEmpty() ? "Markets" : "Results for \"" + query + "\"", 24);
        list.addView(heading, ui.fillWithGap(10));
        HorizontalScrollView windowScroll = new HorizontalScrollView(this);
        windowScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout windows = ui.row();
        windowScroll.addView(windows);
        int[] days = {1, 7, 30, 0};
        String[] names = {"Closes today", "This week", "This month", "Any time"};
        for (int i = 0; i < days.length; i++) {
            int value = days[i];
            windows.addView(ui.chip(names[i], closeWindow() == value, () -> {
                preferences.edit().putInt("explore.window", value).apply();
                exploreShown = 15;
                renderExploreList(list);
                if (value > closingLoadedDays) {
                    list.addView(loadingRow("Finding every market that closes that soon…"), 2);
                    List<JSONObject> have = new ArrayList<>(events);
                    request(() -> closingEvents(have, value), found -> {
                        events.addAll(found);
                        closingLoadedDays = Math.max(closingLoadedDays, value);
                        refreshExploreList();
                    }, error -> {
                        toast("Couldn't load everything closing soon. Check your connection.");
                        renderExploreList(list);
                    });
                }
            }));
        }
        list.addView(windowScroll, ui.fillWithGap(14));
        if (matches.isEmpty()) {
            String none = closeWindow() > 0 ? "Nothing loaded here closes that soon. Try \"Any time\" or load more below."
                    : query.isEmpty() ? "Nothing loaded in this category yet."
                    : "No loaded markets match. Try another word, load more below, or type a full ticker and press search.";
            list.addView(ui.text(none, 15, Ui.MUTED), ui.fillWithGap(12));
        }
        for (int i = 0; i < Math.min(exploreShown, matches.size()); i++) {
            list.addView(eventCard(matches.get(i)), ui.fillWithGap(12));
        }
        if (matches.size() > exploreShown) {
            list.addView(ui.outlineButton("Show more", Ui.INK, 0xFFDCDFE5, () -> {
                exploreShown += 15;
                renderExploreList(list);
            }), ui.fillWithGap(10));
        }
        if (!eventsCursor.isEmpty()) {
            TextView more = ui.outlineButton("Load more from Kalshi", Ui.ACCENT, Ui.ACCENT_SOFT, () -> {});
            more.setOnClickListener(view -> {
                more.setEnabled(false);
                more.setText("Loading…");
                request(() -> loadEventPages(eventsCursor, 2), page -> {
                    events.addAll(page.events);
                    eventsCursor = page.cursor;
                    refreshExploreList();
                }, error -> {
                    more.setEnabled(true);
                    more.setText("Load more from Kalshi");
                    toast("Couldn't load more. Check your connection.");
                });
            });
            list.addView(more, ui.fill());
        }
    }

    private View eventCard(JSONObject event) {
        LinearLayout card = ui.clickableCard(() -> open(() -> showEvent(event)));
        List<JSONObject> markets = activeMarkets(event);
        LinearLayout meta = ui.row();
        TextView context = ui.text(event.optString("category", "Market"), 13, Ui.MUTED);
        context.setSingleLine();
        context.setEllipsize(TextUtils.TruncateAt.END);
        meta.addView(context, ui.weight());
        View closing = closeBadge(earliestClose(event));
        if (closing != null) meta.addView(closing);
        String edge = edgeBadgeFor(event);
        if (edge != null) meta.addView(ui.badge(edge, Ui.ACCENT, Ui.ACCENT_SOFT), ui.margins(WRAP, WRAP, 6, 0, 0, 0));
        card.addView(meta, ui.fillWithGap(6));
        card.addView(ui.headline(event.optString("title"), 19), ui.fillWithGap(6));
        if (markets.size() == 1) {
            JSONObject market = markets.get(0);
            double yes = chance(market);
            LinearLayout row = ui.row();
            LinearLayout left = ui.column();
            left.addView(ui.text(Scanner.label(market), 15, Ui.INK));
            left.addView(ui.shareBar(yes, Ui.YES));
            row.addView(left, ui.weight());
            row.addView(ui.pill(pct(yes), true));
            row.addView(ui.pill(pct(1 - yes), false));
            card.addView(row, ui.margins(MATCH, WRAP, 0, 4, 0, 0));
            View ours = oursLine(market, yes);
            if (ours != null) card.addView(ours, ui.margins(MATCH, WRAP, 0, 6, 0, 0));
        } else {
            markets.sort((a, b) -> Double.compare(chance(b), chance(a)));
            for (int i = 0; i < Math.min(3, markets.size()); i++) {
                JSONObject market = markets.get(i);
                double yes = chance(market);
                LinearLayout row = ui.row();
                LinearLayout left = ui.column();
                TextView label = ui.text(Scanner.label(market), 15, Ui.INK);
                label.setSingleLine();
                label.setEllipsize(TextUtils.TruncateAt.END);
                left.addView(label);
                left.addView(ui.shareBar(yes, Ui.YES));
                row.addView(left, ui.weight());
                Double model = modelChance(market);
                if (model != null) {
                    boolean far = Math.abs(model - yes) >= 0.05;
                    row.addView(ui.badge("Ours " + pct(model), far ? Ui.ACCENT : Ui.MUTED, far ? Ui.ACCENT_SOFT : Ui.SOFT),
                            ui.margins(WRAP, WRAP, 6, 0, 6, 0));
                }
                row.addView(ui.pill(pct(yes), true));
                card.addView(row, ui.margins(MATCH, WRAP, 0, 6, 0, 0));
            }
        }
        double vol = 0;
        for (JSONObject market : markets) vol += KalshiClient.count(market, "volume");
        String footer = compact(vol) + " traded" + (markets.size() > 3 ? " · " + markets.size() + " outcomes" : "");
        card.addView(ui.text(footer, 13, Ui.MUTED), ui.margins(MATCH, WRAP, 0, 10, 0, 0));
        return card;
    }

    /** "Our forecast: 34% YES" line under a single-market card, when we have one. */
    private View oursLine(JSONObject market, double yes) {
        Double model = modelChance(market);
        if (model == null) return null;
        String who = weather.containsKey(market.optString("ticker")) || econ.containsKey(market.optString("ticker"))
                ? "Our forecast" : "The AI";
        double gap = model - yes;
        String lean = Math.abs(gap) < 0.05 ? "agrees with the market" : gap > 0 ? "leans YES" : "leans NO";
        boolean far = Math.abs(gap) >= 0.05;
        LinearLayout row = ui.row();
        row.addView(ui.badge(who + " " + pct(model), far ? Ui.ACCENT : Ui.MUTED, far ? Ui.ACCENT_SOFT : Ui.SOFT));
        row.addView(ui.text("  " + lean, 13, Ui.MUTED), ui.weight());
        return row;
    }

    /** Red under a day, amber under a week, grey after that. */
    private View closeBadge(Instant close) {
        if (close == null) return null;
        long hours = Duration.between(Instant.now(), close).toHours();
        if (hours < 0) return null;
        long days = hours / 24;
        String text = hours < 1 ? "Closes <1h" : hours < 24 ? "Closes in " + hours + "h"
                : days < 60 ? "Closes in " + days + "d" : days < 730 ? "Closes in " + (days / 30) + " mo"
                : "Closes in " + (days / 365) + " yr";
        int fg = hours < 24 ? Ui.NO : days < 7 ? Ui.GOLD : Ui.MUTED;
        int bg = hours < 24 ? Ui.NO_SOFT : days < 7 ? Ui.GOLD_SOFT : Ui.SOFT;
        return ui.badge(text, fg, bg);
    }

    private String edgeBadgeFor(JSONObject event) {
        if (lastScan == null) return null;
        String ticker = event.optString("event_ticker");
        for (Scanner.Opportunity o : lastScan.opportunities) {
            if (o.kind == Scanner.Kind.MOVER || o.kind == Scanner.Kind.NEAR_SURE) continue;
            String other = o.event != null ? o.event.optString("event_ticker")
                    : o.market != null ? o.market.optString("event_ticker") : "";
            if (ticker.equals(other)) return o.badge;
        }
        return null;
    }

    private void renderEdgeCarousel(LinearLayout target) {
        target.removeAllViews();
        LinearLayout heading = ui.row();
        heading.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        heading.addView(ui.headline("Best edges right now", 24), ui.weight());
        TextView all = ui.strong("See all", 14, Ui.ACCENT);
        all.setPadding(ui.dp(8), ui.dp(8), 0, ui.dp(8));
        all.setOnClickListener(v -> showTab(1));
        heading.addView(all);
        target.addView(heading, ui.fillWithGap(12));
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setPadding(ui.dp(20), 0, ui.dp(8), ui.dp(6));
        LinearLayout strip = ui.row();
        strip.setGravity(Gravity.TOP);
        scroll.addView(strip);
        List<Scanner.Opportunity> picks = new ArrayList<>();
        if (lastScan != null) {
            for (Scanner.Opportunity o : lastScan.opportunities) {
                if (o.kind != Scanner.Kind.MOVER && picks.size() < 6) picks.add(o);
            }
        }
        if (picks.isEmpty()) {
            LinearLayout card = ui.card();
            card.addView(ui.headline(scanning ? "Scanning…" : "Find ways to make money", 20), ui.fillWithGap(6));
            card.addView(ui.text(scanning ? scanStatus : "Scan every open Kalshi market for locked-in profits, "
                    + "near-sure plays, model edges and big movers.", 14, Ui.MUTED), ui.fillWithGap(12));
            if (!scanning) card.addView(ui.primaryButton("Scan for edges", Ui.ACCENT, () -> {
                startScan();
                showTab(1);
            }), ui.fill());
            strip.addView(card, new LinearLayout.LayoutParams(ui.dp(310), WRAP));
        } else {
            for (Scanner.Opportunity o : picks) {
                strip.addView(edgeCard(o, true), ui.margins(ui.dp(300), WRAP, 0, 0, 12, 0));
            }
        }
        target.addView(scroll, ui.fillWithGap(18));
    }

    // ---------------------------------------------------------------- event

    private List<JSONObject> activeMarkets(JSONObject event) {
        List<JSONObject> list = new ArrayList<>();
        JSONArray markets = event.optJSONArray("markets");
        for (int i = 0; markets != null && i < markets.length(); i++) {
            JSONObject market = markets.optJSONObject(i);
            if (market != null && Scanner.viewable(market)) list.add(market);
        }
        return list;
    }

    private void showEvent(JSONObject event) {
        LinearLayout content = page(Ui.SURFACE);
        backBar(content, null);
        content.addView(ui.text(event.optString("category", "Event"), 13, Ui.MUTED), ui.fillWithGap(6));
        content.addView(ui.headline(event.optString("title"), 28), ui.fillWithGap(6));
        if (!event.optString("sub_title").isEmpty()) {
            content.addView(ui.text(event.optString("sub_title"), 15, Ui.MUTED), ui.fillWithGap(6));
        }
        LinearLayout insight = ui.column();
        content.addView(insight, ui.fill());
        LinearLayout list = ui.column();
        content.addView(list, ui.fill());
        renderEventMarkets(event, insight, list);
        request(() -> client.event(event.optString("event_ticker")), fresh -> {
            for (Iterator<String> keys = fresh.keys(); keys.hasNext(); ) {
                String key = keys.next();
                if (!event.has(key) || "markets".equals(key)) {
                    try { event.put(key, fresh.get(key)); } catch (Exception ignored) { /* keep old */ }
                }
            }
            renderEventMarkets(event, insight, list);
        }, error -> { /* the cached copy is still shown */ });
    }

    private void renderEventMarkets(JSONObject event, LinearLayout insight, LinearLayout list) {
        insight.removeAllViews();
        list.removeAllViews();
        List<JSONObject> markets = activeMarkets(event);
        markets.sort((a, b) -> Double.compare(chance(b), chance(a)));
        if (markets.size() > 1 && event.optBoolean("mutually_exclusive")) {
            double sum = 0;
            for (JSONObject market : markets) {
                BigDecimal ask = KalshiClient.price(market, "yes_ask");
                if (ask != null) sum += ask.doubleValue();
            }
            LinearLayout box = ui.column();
            box.setBackground(ui.shape(sum < 0.99 ? Ui.GOLD_SOFT : Ui.SOFT, 16, 0));
            box.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
            box.addView(ui.strong("All YES prices add up to " + Math.round(sum * 100) + "%", 15, Ui.INK));
            box.addView(ui.text(sum < 0.99 ? "Under 100%: buying every YES could lock in a profit if one outcome must happen. Check Edges."
                    : "Only one can win, so anything over 100% is the market's built-in margin.", 14, Ui.MUTED));
            insight.addView(box, ui.margins(MATCH, WRAP, 0, 10, 0, 4));
        }
        list.addView(ui.headline("Markets", 24), ui.margins(MATCH, WRAP, 0, 16, 0, 4));
        if (markets.isEmpty()) {
            list.addView(ui.text("No open contracts in this event right now.", 15, Ui.MUTED));
            return;
        }
        LinearLayout rows = ui.column();
        list.addView(rows, ui.fill());
        int[] shown = {0};
        Runnable more = new Runnable() {
            public void run() {
                int end = Math.min(shown[0] + 10, markets.size());
                for (int i = shown[0]; i < end; i++) rows.addView(marketRow(event, markets.get(i)), ui.fill());
                shown[0] = end;
                if (end < markets.size()) {
                    TextView button = ui.outlineButton("Show " + (markets.size() - end) + " more", Ui.INK, 0xFFDCDFE5, () -> {});
                    Runnable self = this;
                    button.setOnClickListener(v -> {
                        rows.removeView(button);
                        self.run();
                    });
                    rows.addView(button, ui.margins(MATCH, WRAP, 0, 10, 0, 0));
                }
            }
        };
        more.run();
    }

    private View marketRow(JSONObject event, JSONObject market) {
        LinearLayout wrap = ui.column();
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(12), 0, ui.dp(12));
        LinearLayout left = ui.column();
        LinearLayout labelRow = ui.row();
        TextView label = ui.text(Scanner.label(market), 16, Ui.INK);
        label.setMaxLines(2);
        label.setEllipsize(TextUtils.TruncateAt.END);
        labelRow.addView(label, new LinearLayout.LayoutParams(0, WRAP, 1));
        Double model = modelChance(market);
        if (model != null) {
            TextView badge = ui.badge("Model " + pct(model), Ui.ACCENT, Ui.ACCENT_SOFT);
            labelRow.addView(badge, ui.margins(WRAP, WRAP, 6, 0, 0, 0));
        }
        left.addView(labelRow, ui.fill());
        left.addView(ui.shareBar(chance(market), Ui.YES));
        row.addView(left, ui.weight());
        BigDecimal yes = KalshiClient.price(market, "yes_ask");
        BigDecimal no = KalshiClient.price(market, "no_ask");
        row.addView(ui.pill(yes == null ? "—" : pct(yes.doubleValue()), true));
        row.addView(ui.pill(no == null ? "—" : pct(no.doubleValue()), false));
        ui.clickable(row, ui.shape(Ui.SURFACE, 0, 0), () -> open(() -> showMarket(market, event)));
        wrap.addView(row, ui.fill());
        wrap.addView(ui.divider());
        return wrap;
    }

    // ---------------------------------------------------------------- market

    private Double modelChance(JSONObject market) {
        String ticker = market.optString("ticker");
        WeatherResearch.Estimate estimate = weather.get(ticker);
        if (estimate != null) return estimate.probability(true);
        if (econ.containsKey(ticker)) return econ.get(ticker);
        ClaudeResearch.Result research = research(ticker);
        return research == null ? null : research.probabilityYes;
    }

    private ClaudeResearch.Result research(String ticker) {
        if (aiCache.containsKey(ticker)) return aiCache.get(ticker);
        String stored = preferences.getString("ai." + ticker, null);
        ClaudeResearch.Result result = null;
        if (stored != null) {
            try { result = ClaudeResearch.Result.fromJson(new JSONObject(stored)); } catch (Exception ignored) { /* drop */ }
        }
        aiCache.put(ticker, result);
        return result;
    }

    private void saveResearch(JSONObject market, ClaudeResearch.Result result) {
        String ticker = market.optString("ticker");
        background.submit(() -> {
            try (ForecastHistory h = new ForecastHistory(this)) {
                h.append(market, "AI " + result.model, result.probabilityYes, "research");
            } catch (android.database.SQLException ignored) { /* preserve cached research */ }
        });
        aiCache.put(ticker, result);
        try {
            preferences.edit().putString("ai." + ticker, result.toJson().toString())
                    .putString("aimkt." + ticker, market.toString()).apply();
        } catch (Exception ignored) { /* memory only */ }
    }

    private void showMarket(JSONObject market, JSONObject event) {
        String ticker = market.optString("ticker");
        LinearLayout content = page(Ui.SURFACE);
        ImageView star = ui.roundIcon(watched(ticker) ? "ic_star_filled" : "ic_star", "Watch", () -> {});
        star.setOnClickListener(v -> {
            toggleWatch(market);
            star.setImageDrawable(ui.icon(watched(ticker) ? "ic_star_filled" : "ic_star"));
            toast(watched(ticker) ? "Added to your watchlist" : "Removed from your watchlist");
        });
        backBar(content, star);
        LinearLayout holder = ui.column();
        content.addView(holder, ui.fill());
        renderMarket(holder, market, event, null);
        request(() -> {
            JSONObject fresh = client.market(ticker);
            JSONObject book = null;
            try { book = client.book(ticker); } catch (Exception ignored) { /* calculator falls back to asks */ }
            if (!weather.containsKey(ticker) && WeatherResearch.cityFor(fresh) != null) {
                try {
                    WeatherResearch.Estimate estimate = WeatherResearch.fetchEstimate(fresh);
                    if (estimate != null) weather.put(ticker, estimate);
                } catch (Exception ignored) { /* model optional */ }
            }
            return new Object[]{fresh, book};
        }, loaded -> {
            JSONObject fresh = (JSONObject) loaded[0];
            if (watched(ticker)) saveWatch(fresh);
            renderMarket(holder, fresh, event, (JSONObject) loaded[1]);
        }, error -> toast("Couldn't refresh prices. Showing the last ones we had."));
    }

    private void renderMarket(LinearLayout holder, JSONObject market, JSONObject event, JSONObject book) {
        holder.removeAllViews();
        if (!Scanner.viewable(market) || (event != null && Scanner.crypto(event))) {
            holder.addView(ui.text("This market isn't trading right now, or it's crypto (excluded).", 14, Ui.MUTED));
            return;
        }
        String ticker = market.optString("ticker");
        String eventTitle = event != null ? event.optString("title") : "";
        if (!eventTitle.isEmpty() && !eventTitle.equals(market.optString("title"))) {
            holder.addView(ui.text(eventTitle, 13, Ui.MUTED), ui.fillWithGap(4));
        }
        String question = Scanner.label(market);
        if (question.equals(eventTitle) || question.isEmpty()) question = market.optString("title");
        holder.addView(ui.headline(question, 28), ui.fillWithGap(4));
        holder.addView(ui.text(Scanner.until(Scanner.closes(market)) + (Scanner.viewable(market) ? "" : " · not trading"),
                14, Ui.MUTED), ui.fillWithGap(14));

        double marketChance = chance(market);
        WeatherResearch.Estimate estimate = weather.get(ticker);
        ClaudeResearch.Result research = research(ticker);
        Double econYes = econ.get(ticker);
        Double model = estimate != null ? Double.valueOf(estimate.probability(true)) : econYes != null ? econYes
                : research != null ? Double.valueOf(research.probabilityYes) : null;

        LinearLayout boxes = ui.row();
        boxes.addView(numberBox("Kalshi traders say", pct(marketChance), false), ui.weight());
        View gap = new View(this);
        boxes.addView(gap, new LinearLayout.LayoutParams(ui.dp(10), 1));
        boxes.addView(numberBox(estimate != null ? "Our forecast says" : econYes != null ? "Our gas model says"
                        : research != null ? "The AI says" : "Our model says",
                model == null ? "—" : pct(model), true), ui.weight());
        holder.addView(boxes, ui.fillWithGap(4));
        holder.addView(ui.text("Chance that YES happens", 12.5f, Ui.MUTED), ui.fillWithGap(14));

        holder.addView(verdictCard(market, estimate, research), ui.fillWithGap(14));

        BigDecimal yesAsk = KalshiClient.price(market, "yes_ask");
        BigDecimal noAsk = KalshiClient.price(market, "no_ask");
        LinearLayout buttons = ui.row();
        LinearLayout planner = ui.column();
        boolean[] side = {true};
        Runnable[] replan = {() -> {}};
        TextView yes = ui.primaryButton("Yes · " + (yesAsk == null ? "—" : cents(yesAsk.doubleValue())), Ui.YES, () -> {});
        TextView no = ui.outlineButton("No · " + (noAsk == null ? "—" : cents(noAsk.doubleValue())), Ui.NO, Ui.NO_LINE, () -> {});
        buttons.addView(yes, ui.weight());
        View between = new View(this);
        buttons.addView(between, new LinearLayout.LayoutParams(ui.dp(10), 1));
        buttons.addView(no, ui.weight());
        holder.addView(buttons, ui.fillWithGap(6));
        holder.addView(ui.text("Tap a side to plan a trade. You buy in the Kalshi app; MarketEdge never trades.",
                12.5f, Ui.MUTED), ui.fillWithGap(10));

        LinearLayout plan = holder;
        View planSection = ui.disclosure("Plan a trade", money(cash().doubleValue()) + " cash", planner, false);
        yes.setOnClickListener(v -> { side[0] = true; replan[0].run(); openSection(planSection); });
        no.setOnClickListener(v -> { side[0] = false; replan[0].run(); openSection(planSection); });
        plan.addView(planSection, ui.fill());
        buildPlanner(planner, market, book, model, side, replan);

        EconData.Topic topic = EconData.topicFor(market, event);
        if (topic != null) {
            LinearLayout data = ui.column();
            holder.addView(ui.disclosure("Latest data", topic.name, data, false), ui.fill());
            econSection(data, topic);
        }
        if (research != null) {
            LinearLayout ai = ui.column();
            aiDetails(ai, research);
            holder.addView(ui.disclosure("What the AI found", ago(research.at), ai, false), ui.fill());
        }
        LinearLayout rules = ui.column();
        rules.addView(ui.text(market.optString("rules_primary", "Rules unavailable"), 15, Ui.INK), ui.fillWithGap(8));
        if (!market.optString("rules_secondary").isEmpty()) {
            rules.addView(ui.text(market.optString("rules_secondary"), 14, Ui.MUTED), ui.fillWithGap(8));
        }
        holder.addView(ui.disclosure("How it settles", "", rules, false), ui.fill());
        LinearLayout details = ui.column();
        details.addView(ui.text("Ticker " + ticker + "\nTraded " + compact(KalshiClient.count(market, "volume"))
                + " contracts · " + compact(KalshiClient.count(market, "volume_24h")) + " today"
                + "\nOpen interest " + compact(KalshiClient.count(market, "open_interest"))
                + "\nYES bid/ask " + priceText(market, "yes_bid") + " / " + priceText(market, "yes_ask")
                + "\nCloses " + localTime(market.optString("close_time")), 14, Ui.MUTED), ui.fillWithGap(10));
        holder.addView(ui.disclosure("Details", "", details, false), ui.fill());
        holder.addView(ui.divider());
    }

    private void openSection(View section) {
        LinearLayout wrapper = (LinearLayout) section;
        View bodyView = wrapper.getChildAt(2);
        if (bodyView.getVisibility() != View.VISIBLE) wrapper.getChildAt(1).performClick();
        section.post(() -> section.getParent().requestChildFocus(section, section));
    }

    private View numberBox(String label, String value, boolean accent) {
        LinearLayout box = ui.column();
        box.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        box.setBackground(accent ? ui.shape(Ui.ACCENT_SOFT, 16, 0) : ui.shape(Ui.SURFACE, 16, Ui.LINE));
        box.addView(ui.strong(label, 13, accent ? Ui.ACCENT : Ui.MUTED));
        box.addView(ui.big(value, 34, accent ? Ui.ACCENT : Ui.INK));
        return box;
    }

    private View verdictCard(JSONObject market, WeatherResearch.Estimate estimate, ClaudeResearch.Result research) {
        LinearLayout card = ui.column();
        card.setBackground(ui.shape(Ui.INK, 18, 0));
        card.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(16));
        String title;
        String side = null;
        String detail;
        if (estimate != null) {
            boolean yes = estimate.bestSideIsYes();
            if (!estimate.clearsStress(yes) && estimate.clearsStress(!yes)) yes = !yes;
            double ev = estimate.expectedValue(yes);
            BigDecimal sideAsk = KalshiClient.price(market, yes ? "yes_ask" : "no_ask");
            boolean suspicious = sideAsk != null && Math.abs(estimate.probability(yes) - sideAsk.doubleValue()) > 0.30;
            if (estimate.longShotPaused(yes) && ev > 0) {
                title = "Pass for now";
                detail = estimate.explain() + " " + (yes ? "YES" : "NO") + " is a long shot here, and the model has been "
                        + "too hopeful on long shots. They're paused until it has " + WeatherResearch.TRUST_DAYS
                        + " settled days for this city.";
            } else if (suspicious && ev > 0) {
                title = "Check first";
                detail = estimate.explain() + " That's far from the market's " + pct(sideAsk.doubleValue())
                        + ". A gap this big usually means traders know something the model doesn't. Ask the AI before betting.";
            } else if (estimate.clearsStress(yes)) {
                title = "Lean " + (yes ? "YES" : "NO");
                side = "+" + cents(ev) + " / contract";
                detail = estimate.explain() + " The edge still holds if the day runs 1°F warmer or colder than that.";
            } else if (ev > 0) {
                title = "Close call";
                detail = estimate.explain() + " " + (yes ? "YES" : "NO") + " looks slightly cheap, but a 1°F forecast miss wipes out the edge.";
            } else {
                title = "Pass";
                detail = estimate.explain() + " That's in line with the price, so there's no edge after fees.";
            }
        } else if (research != null) {
            Scanner.Opportunity pick = Scanner.fromResearch(market, research);
            if (pick != null) {
                title = "Lean " + (pick.yes ? "YES" : "NO");
                side = "+" + cents(pick.profitPerContract) + " / contract";
            } else {
                title = "Pass";
            }
            detail = research.summary + "\n\nAI confidence: " + research.confidence + ".";
        } else {
            title = "No call yet";
            detail = WeatherResearch.cityFor(market) != null ? "Loading the weather model…"
                    : "Our built-in model covers daily-high weather markets. For this one, ask the AI to research the news and give its odds.";
        }
        LinearLayout top = ui.row();
        top.addView(ui.big(title, 26, Ui.SURFACE), ui.weight());
        if (side != null) top.addView(ui.strong(side, 14, 0xFF9FB0FF));
        card.addView(top, ui.fillWithGap(6));
        card.addView(ui.text(detail, 15, 0xFFD6D9E0), ui.fill());
        if (estimate == null && Scanner.viewable(market)) {
            boolean hasKey = vault.has(Vault.ANTHROPIC);
            TextView ask = ui.primaryButton(hasKey ? (research == null ? "Ask AI to research (≈10–30¢)" : "Research again")
                    : "Add an Anthropic key to use AI", Ui.ACCENT, () -> {});
            ask.setOnClickListener(v -> {
                if (!hasKey) {
                    showTab(4);
                    return;
                }
                ask.setEnabled(false);
                ask.setText("Researching… this takes about a minute");
                String key = vault.get(Vault.ANTHROPIC);
                String model = preferences.getString("ai.model", ClaudeResearch.OPUS);
                request(() -> ClaudeResearch.research(key, model, market, econContext(market)), result -> {
                    saveResearch(market, result);
                    addAiOpportunity(market, result);
                    toast("Done. That lookup cost about " + cents(result.costDollars) + ".");
                    if (current != null) show(current);
                }, error -> {
                    ask.setEnabled(true);
                    ask.setText("Try again");
                    toast(ClaudeResearch.friendlyError(error));
                });
            });
            card.addView(ask, ui.margins(MATCH, WRAP, 0, 14, 0, 0));
        }
        return card;
    }

    private void aiDetails(LinearLayout target, ClaudeResearch.Result research) {
        for (String point : research.keyPoints) target.addView(ui.text("•  " + point, 15, Ui.INK), ui.fillWithGap(6));
        for (String source : research.sources) {
            TextView link = ui.text(Uri.parse(source).getHost() == null ? source : Uri.parse(source).getHost(), 14, Ui.ACCENT);
            link.setPadding(0, ui.dp(6), 0, ui.dp(6));
            link.setOnClickListener(v -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(source))); } catch (Exception ignored) { /* no browser */ }
            });
            target.addView(link);
        }
        target.addView(ui.text("Estimated by " + research.model + " · cost about " + cents(research.costDollars)
                + ". AI can be wrong: check the sources.", 12.5f, Ui.MUTED), ui.fillWithGap(10));
    }

    private void addAiOpportunity(JSONObject market, ClaudeResearch.Result result) {
        Scanner.Opportunity paper = Scanner.fromResearch(market, result);
        if (paper != null) {
            paper.event = eventOf(market);
            PaperRunner.logPicks(this, java.util.Collections.singletonList(paper));
        }
        if (lastScan == null) return;
        String ticker = market.optString("ticker");
        lastScan.opportunities.removeIf(o -> o.kind == Scanner.Kind.AI && o.market != null
                && ticker.equals(o.market.optString("ticker")));
        Scanner.Opportunity pick = Scanner.fromResearch(market, result);
        if (pick != null) {
            List<Scanner.Opportunity> all = new ArrayList<>(lastScan.opportunities);
            all.add(pick);
            lastScan.opportunities.clear();
            lastScan.opportunities.addAll(Scanner.rank(all));
        }
    }

    private void buildPlanner(LinearLayout target, JSONObject market, JSONObject book, Double modelYes,
                              boolean[] side, Runnable[] replan) {
        LinearLayout sides = ui.row();
        target.addView(sides, ui.fillWithGap(10));
        EditText quantity = new EditText(this);
        quantity.setInputType(InputType.TYPE_CLASS_NUMBER);
        quantity.setText("10");
        quantity.setTextSize(16);
        quantity.setSingleLine();
        quantity.setContentDescription("Number of contracts");
        LinearLayout qtyRow = ui.row();
        qtyRow.addView(ui.text("Contracts", 15, Ui.INK), ui.weight());
        qtyRow.addView(quantity, new LinearLayout.LayoutParams(ui.dp(110), WRAP));
        target.addView(qtyRow, ui.fill());
        SeekBar slider = new SeekBar(this);
        slider.setContentDescription("Contracts within your planning cash");
        target.addView(slider, ui.fillWithGap(8));
        TextView result = ui.text("", 15, Ui.INK);
        result.setLineSpacing(ui.dp(5), 1f);
        target.addView(result, ui.fillWithGap(12));

        Runnable compute = () -> {
            int qty;
            try { qty = Integer.parseInt(quantity.getText().toString()); } catch (NumberFormatException e) { qty = 0; }
            List<KalshiClient.Level> offers = offers(market, book, side[0]);
            KalshiClient.Quote quote = KalshiClient.estimate(offers, qty);
            if (quote == null) {
                result.setText(offers.isEmpty() ? "No one is selling this side right now."
                        : "Not enough contracts for sale at visible prices. Try fewer.");
                return;
            }
            double cost = quote.cost.doubleValue();
            double win = qty - cost;
            double breakeven = cost / qty;
            StringBuilder text = new StringBuilder();
            text.append("Cost with fees  ").append(money(cost)).append("  (fees ").append(money(quote.fees.doubleValue())).append(")")
                    .append("\nIf ").append(side[0] ? "YES" : "NO").append(" wins  +").append(money(win))
                    .append("\nIf it loses  −").append(money(cost))
                    .append("\nNeeds to win more than ").append(pct(breakeven)).append(" of the time to pay off");
            if (modelYes != null) {
                double p = side[0] ? modelYes : 1 - modelYes;
                text.append("\nModel's expected profit  ").append(signed(p * qty - cost));
            }
            if (cost > cash().doubleValue()) text.append("\nThat's more than your planning cash of ").append(money(cash().doubleValue())).append('.');
            result.setText(text);
        };
        Runnable refreshSlider = () -> {
            int max = KalshiClient.affordable(offers(market, book, side[0]), cash());
            slider.setMax(Math.max(1, max));
            try { slider.setProgress(Integer.parseInt(quantity.getText().toString())); } catch (NumberFormatException e) { slider.setProgress(0); }
        };
        replan[0] = () -> {
            sides.removeAllViews();
            sides.addView(ui.chip("Buy YES", side[0], () -> { side[0] = true; replan[0].run(); }));
            sides.addView(ui.chip("Buy NO", !side[0], () -> { side[0] = false; replan[0].run(); }));
            refreshSlider.run();
            compute.run();
        };
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser) {
                    quantity.setText(String.valueOf(Math.max(1, progress)));
                    compute.run();
                }
            }
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {}
        });
        quantity.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) { compute.run(); }
        });
        if (book == null) {
            target.addView(ui.text("Order book not loaded, so this uses the best listed price only.", 12.5f, Ui.MUTED), ui.fillWithGap(8));
        }
        long loadedAt = System.currentTimeMillis();
        target.addView(ui.outlineButton("Paper buy (fake money)", Ui.ACCENT, Ui.ACCENT_SOFT, () -> {
            int qty;
            try { qty = Integer.parseInt(quantity.getText().toString()); } catch (NumberFormatException e) { qty = 0; }
            if (book == null || !Scanner.viewable(market) || System.currentTimeMillis()-loadedAt > 120000) {
                toast("Refresh this market for a live book first.");
                return;
            }
            KalshiClient.Quote quote = KalshiClient.estimate(KalshiClient.offers(book, side[0]), qty);
            if (quote == null) {
                toast("Pick a size the order book can fill first.");
                return;
            }
            JSONObject event = eventOf(market);
            JSONObject bet = PaperBook.manual(market, side[0], qty, quote.cost.doubleValue(), modelYes,
                    PaperRunner.aiYes(preferences, market.optString("ticker")),
                    event == null ? "" : event.optString("category"), System.currentTimeMillis());
            if (bet == null) {
                toast("Couldn't log that one.");
                return;
            }
            PaperRunner.add(this, bet);
            toast("Paper bet logged: " + qty + " " + (side[0] ? "YES" : "NO") + " for " + money(quote.cost.doubleValue())
                    + ". Track it on the Scoreboard.");
        }), ui.fillWithGap(8));
        replan[0].run();
    }

    private static List<KalshiClient.Level> offers(JSONObject market, JSONObject book, boolean yes) {
        List<KalshiClient.Level> offers = book == null ? new ArrayList<>() : KalshiClient.offers(book, yes);
        if (offers.isEmpty()) {
            BigDecimal ask = KalshiClient.price(market, yes ? "yes_ask" : "no_ask");
            if (ask != null) offers.add(new KalshiClient.Level(ask, 10000));
        }
        return offers;
    }

    /** Official numbers for the AI to read first, on econ markets. Runs off the main thread. */
    private String econContext(JSONObject market) {
        try {
            EconData.Topic topic = EconData.topicFor(market, eventOf(market));
            if (topic == null) return null;
            if (!vault.has(Vault.FRED) && !vault.has(Vault.EIA) && !vault.has(Vault.BLS)) return null;
            EconData.Series series = EconData.fetch(topic, vault);
            StringBuilder text = new StringBuilder("Official data, " + topic.name + " (" + series.source + "), oldest to newest: ");
            for (int i = 0; i < series.values.size(); i++) {
                if (i > 0) text.append("; ");
                text.append(series.dates.get(i)).append(" ").append(series.format(series.values.get(i)));
            }
            Double gasYes = econ.get(market.optString("ticker"));
            if (gasYes != null) {
                text.append(". Our statistical gas model gives YES about ").append(Math.round(gasYes * 100)).append("%.");
            }
            return text.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    private void econSection(LinearLayout target, EconData.Topic topic) {
        if (!vault.has(Vault.FRED) && !vault.has(Vault.EIA) && !vault.has(Vault.BLS)) {
            target.addView(ui.text("Add a FRED, EIA or BLS key in Settings to see the official numbers behind this market.", 15, Ui.MUTED), ui.fillWithGap(10));
            return;
        }
        target.addView(loadingRow("Loading " + topic.name.toLowerCase(Locale.ROOT) + "…"));
        request(() -> EconData.fetch(topic, vault), series -> {
            target.removeAllViews();
            int last = series.values.size() - 1;
            target.addView(ui.big(series.format(series.values.get(last)), 32, Ui.INK));
            target.addView(ui.text("Latest (" + series.dates.get(last) + ") · " + series.source, 13, Ui.MUTED), ui.fillWithGap(10));
            target.addView(miniBars(series), new LinearLayout.LayoutParams(MATCH, ui.dp(70)));
            target.addView(ui.text(series.dates.get(0) + " → " + series.dates.get(last), 12.5f, Ui.MUTED), ui.fillWithGap(12));
        }, error -> {
            target.removeAllViews();
            target.addView(ui.text(error instanceof Http.Failure ? "The data source turned down the request. Check the key in Settings."
                    : String.valueOf(error.getMessage()), 15, Ui.MUTED), ui.fillWithGap(10));
        });
    }

    private View miniBars(EconData.Series series) {
        LinearLayout bars = ui.row();
        bars.setGravity(Gravity.BOTTOM);
        double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
        for (double v : series.values) { min = Math.min(min, v); max = Math.max(max, v); }
        boolean signed = series.topic.change;
        double low = signed ? Math.min(0, min) : min - (max - min) * 0.3 - 1e-9;
        double span = Math.max(1e-9, max - low);
        for (int i = 0; i < series.values.size(); i++) {
            double v = series.values.get(i);
            View bar = new View(this);
            bar.setBackground(ui.shape(i == series.values.size() - 1 ? Ui.ACCENT : 0xFFC9D0FF, 3, 0));
            int height = (int) Math.max(ui.dp(3), ui.dp(66) * (Math.abs(v - low) / span));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, height, 1);
            params.setMargins(ui.dp(2), 0, ui.dp(2), 0);
            bars.addView(bar, params);
        }
        bars.setContentDescription(series.topic.name + " recent values");
        return bars;
    }

    // ---------------------------------------------------------------- edges (scanner)

    private void startScan() {
        if (scanning) return;
        scanning = true;
        scanStatus = "Starting…";
        Scanner.Settings settings = new Scanner.Settings();
        settings.feed = preferences.getString("weekly.feed", "");
        settings.budget = PaperRunner.stake(this);
        settings.maxDays = Math.min(7, preferences.getInt("scan.days", 7));
        settings.includeWeather = preferences.getBoolean("scan.weather", true);
        settings.skip = Scanner.skipSet(preferences.getString("scan.skip", "Crypto"));
        activeScan = settings;
        background.submit(() -> {
            try {
                PaperRunner.loadGas(vault, settings);
                Scanner.Result result = Scanner.scan(client, settings, message -> main.post(() -> {
                    scanStatus = message;
                    if (scanListener != null) scanListener.run();
                }));
                ForecastHistory.scan(this, result);
                PaperRunner.saveWeatherBias(preferences);
                main.post(() -> {
                    weather.putAll(result.weather);
                    econ.putAll(result.econ);
                    for (JSONObject market : researchedMarkets(result)) {
                        Scanner.Opportunity pick = Scanner.fromResearch(market, research(market.optString("ticker")));
                        if (pick != null) result.opportunities.add(pick);
                    }
                    List<Scanner.Opportunity> ranked = Scanner.rank(result.opportunities);
                    result.opportunities.clear();
                    result.opportunities.addAll(ranked);
                    lastScan = result;
                    int logged = PaperRunner.logPicks(this, result.opportunities);
                    preferences.edit().putLong("paper.lastScan", System.currentTimeMillis()).apply();
                    if (logged > 0) toast(logged + " new picks added to the paper scoreboard");
                    events.clear();
                    events.addAll(result.events);
                    closingLoadedDays = Math.min(7, preferences.getInt("scan.days", 7));
                    eventsCursor = "";
                    eventsLoaded = true;
                    scanning = false;
                    activeScan = null;
                    if (scanListener != null) scanListener.run();
                });
            } catch (Exception error) {
                main.post(() -> {
                    scanning = false;
                    activeScan = null;
                    scanStatus = "The scan failed: " + (error instanceof Http.Failure
                            ? "Kalshi returned HTTP " + ((Http.Failure) error).status : "check your connection") + ".";
                    if (scanListener != null) scanListener.run();
                });
            }
        });
    }

    /** Markets in a fresh scan that already have AI research saved within the last day. */
    private List<JSONObject> researchedMarkets(Scanner.Result result) {
        List<JSONObject> list = new ArrayList<>();
        long cutoff = System.currentTimeMillis() - 24 * 3600_000L;
        for (JSONObject event : result.events) {
            JSONArray markets = event.optJSONArray("markets");
            for (int i = 0; markets != null && i < markets.length(); i++) {
                JSONObject market = markets.optJSONObject(i);
                if (!Scanner.tradable(market)) continue;
                String ticker = market.optString("ticker");
                if (!preferences.contains("ai." + ticker) && !aiCache.containsKey(ticker)) continue;
                ClaudeResearch.Result research = research(ticker);
                if (research != null && research.at > cutoff) list.add(market);
            }
        }
        return list;
    }

    private void showEdges() {
        LinearLayout content = page(Ui.BG);
        content.addView(ui.headline("Edges", 34), ui.fillWithGap(4));
        content.addView(ui.text("Non-crypto markets closing within seven days, best first.", 15, Ui.MUTED), ui.fillWithGap(14));
        LinearLayout status = ui.column();
        content.addView(status, ui.fill());
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = ui.row();
        chipScroll.addView(chips);
        content.addView(chipScroll, ui.fillWithGap(14));
        LinearLayout list = ui.column();
        content.addView(list, ui.fill());
        Runnable render = () -> renderEdges(status, chips, list);
        scanListener = render;
        render.run();
    }

    private void renderEdges(LinearLayout status, LinearLayout chips, LinearLayout list) {
        status.removeAllViews();
        chips.removeAllViews();
        list.removeAllViews();
        int researched = researchedTickers().size();
        if (researched > 0) {
            LinearLayout entry = ui.clickableCard(() -> open(this::showAiResults));
            LinearLayout row = ui.row();
            row.addView(ui.plainIcon("ic_sparkle", Ui.ACCENT, 22));
            LinearLayout text = ui.column();
            text.setPadding(ui.dp(10), 0, 0, 0);
            text.addView(ui.strong("AI research results (" + researched + ")", 16, Ui.INK));
            text.addView(ui.text("Everything the AI has looked at, its odds and why", 13.5f, Ui.MUTED));
            row.addView(text, ui.weight());
            row.addView(ui.plainIcon("ic_chevron", Ui.MUTED, 20));
            entry.addView(row, ui.fill());
            status.addView(entry, ui.fillWithGap(12));
        }
        if (scanning) {
            LinearLayout row = ui.row();
            ProgressBar spinner = new ProgressBar(this);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(Ui.ACCENT));
            row.addView(spinner, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
            TextView text = ui.text(scanStatus, 15, Ui.INK);
            text.setPadding(ui.dp(10), 0, 0, 0);
            row.addView(text, ui.weight());
            status.addView(row, ui.fillWithGap(10));
            if (activeScan != null) {
                boolean stopping = activeScan.stop;
                status.addView(ui.outlineButton(stopping ? "Wrapping up with what's found…" : "Stop and show what's found so far",
                        Ui.INK, 0xFFDCDFE5, () -> {
                            if (activeScan != null) activeScan.stop = true;
                            renderEdges(status, chips, list);
                        }), ui.fillWithGap(14));
            }
        } else if (lastScan != null) {
            LinearLayout row = ui.row();
            row.addView(ui.text("Scanned " + compact(lastScan.marketsChecked) + " markets at "
                    + DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(ZoneId.systemDefault()).format(lastScan.finishedAt),
                    14, Ui.MUTED), ui.weight());
            LinearLayout options = ui.column();
            scanOptions(options);
            status.addView(options, ui.fillWithGap(6));
            TextView again = ui.chip("Scan again", false, this::startScan);
            row.addView(again);
            status.addView(row, ui.fillWithGap(12));
            if (vault.has(Vault.ANTHROPIC)) {
                status.addView(ui.outlineButton("Have the AI research…", Ui.ACCENT, Ui.ACCENT_SOFT,
                        () -> open(this::showAiPicker)), ui.fillWithGap(14));
            }
        } else if (!scanStatus.isEmpty() && scanStatus.startsWith("The scan failed")) {
            status.addView(errorCard("Scan didn't finish", scanStatus, this::startScan), ui.fillWithGap(14));
        }
        if (lastScan == null) {
            if (!scanning) {
                LinearLayout card = ui.card();
                card.addView(ui.headline("Run your first scan", 22), ui.fillWithGap(8));
                card.addView(ui.text("MarketEdge reads every open Kalshi market (takes a minute) and looks for:\n\n"
                        + "•  Free money: price math that locks in a profit\n"
                        + "•  Model edges: our weather model disagrees with the price\n"
                        + "•  Likely wins: heavy favorites that settle soon\n"
                        + "•  Movers: big swings worth researching\n\n"
                        + "With an Anthropic key, the AI can research any of them too.", 15, Ui.INK), ui.fillWithGap(14));
                LinearLayout options = ui.column();
                scanOptions(options);
                card.addView(options, ui.fillWithGap(14));
                card.addView(ui.primaryButton("Scan selected categories", Ui.ACCENT, this::startScan), ui.fill());
                list.addView(card, ui.fill());
            }
            return;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("All", lastScan.opportunities.size());
        for (Scanner.Kind kind : Scanner.Kind.values()) counts.put(kind.label, 0);
        for (Scanner.Opportunity o : lastScan.opportunities) counts.put(o.kind.label, counts.get(o.kind.label) + 1);
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() == 0 && !entry.getKey().equals("All")) continue;
            String label = entry.getKey();
            chips.addView(ui.chip(label + " " + entry.getValue(), label.equals(edgeFilter), () -> {
                edgeFilter = label;
                renderEdges(status, chips, list);
            }));
        }
        int shown = 0;
        for (Scanner.Opportunity o : lastScan.opportunities) {
            if (!edgeFilter.equals("All") && !edgeFilter.equals(o.kind.label)) continue;
            list.addView(edgeCard(o, false), ui.fillWithGap(12));
            if (++shown >= 60) break;
        }
        if (shown == 0) {
            list.addView(ui.text("Nothing here this time. Markets change fast, so scan again later.", 15, Ui.MUTED));
        }
        list.addView(ui.text("These are leads, not guarantees. Prices move, and the favorite doesn't always win.",
                12.5f, Ui.MUTED), ui.margins(MATCH, WRAP, 0, 10, 0, 0));
    }

    private View edgeCard(Scanner.Opportunity o, boolean compactCard) {
        LinearLayout card = ui.clickableCard(() -> {
            if (o.market != null && Scanner.viewable(o.market)) open(() -> showMarket(o.market, o.event));
            else if (o.event != null) open(() -> showEvent(o.event));
        });
        LinearLayout top = ui.row();
        TextView context = ui.text(o.context, 13, Ui.MUTED);
        context.setSingleLine();
        context.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(context, ui.weight());
        int fg, bg;
        switch (o.kind) {
            case FREE_MONEY: fg = Ui.GOLD; bg = Ui.GOLD_SOFT; break;
            case NEAR_SURE: fg = Ui.YES; bg = Ui.YES_SOFT; break;
            case MOVER: fg = Ui.INK; bg = Ui.SOFT; break;
            default: fg = o.yes ? Ui.ACCENT : Ui.NO; bg = o.yes ? Ui.ACCENT_SOFT : Ui.NO_SOFT;
        }
        top.addView(ui.badge(o.badge, fg, bg), ui.margins(WRAP, WRAP, 8, 0, 0, 0));
        card.addView(top, ui.fillWithGap(8));
        TextView title = ui.headline(o.title, 19);
        if (compactCard) {
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
        }
        card.addView(title, ui.fillWithGap(8));
        Instant edgeClose = o.close != null ? o.close : o.market != null ? Scanner.closes(o.market)
                : o.event != null ? earliestClose(o.event) : null;
        View edgeClosing = closeBadge(edgeClose);
        if (edgeClosing != null) {
            LinearLayout closeRow = ui.row();
            closeRow.addView(edgeClosing);
            card.addView(closeRow, ui.fillWithGap(10));
        }
        if (!Double.isNaN(o.modelChance)) {
            LinearLayout boxes = ui.row();
            String side = o.yes ? "YES" : "NO";
            boxes.addView(numberBox("Kalshi traders say", pct(o.marketChance), false), ui.weight());
            View gap = new View(this);
            boxes.addView(gap, new LinearLayout.LayoutParams(ui.dp(8), 1));
            boxes.addView(numberBox(o.kind == Scanner.Kind.AI ? "The AI says" : "Our forecast says", pct(o.modelChance), true), ui.weight());
            card.addView(boxes, ui.fillWithGap(4));
            card.addView(ui.text("Chance that " + side + " wins", 12.5f, Ui.MUTED), ui.fillWithGap(10));
        }
        ClaudeResearch.Result aiTake = o.kind != Scanner.Kind.AI && o.market != null
                ? research(o.market.optString("ticker")) : null;
        if (aiTake != null) {
            LinearLayout aiRow = ui.row();
            aiRow.addView(ui.badge("AI " + pct(aiTake.probabilityYes) + " YES", Ui.ACCENT, Ui.ACCENT_SOFT));
            TextView aiText = ui.text("  " + aiTake.summary, 13.5f, Ui.MUTED);
            aiText.setMaxLines(2);
            aiText.setEllipsize(TextUtils.TruncateAt.END);
            aiRow.addView(aiText, ui.weight());
            card.addView(aiRow, ui.fillWithGap(10));
        }
        TextView why = ui.text(o.why, 14.5f, 0xFF3A404C);
        if (compactCard) {
            why.setMaxLines(3);
            why.setEllipsize(TextUtils.TruncateAt.END);
        }
        card.addView(why, ui.fillWithGap(6));
        TextView confidence = ui.strong(o.kind.label + " · " + o.confidence, 12.5f, Ui.MUTED);
        card.addView(confidence, ui.fill());
        String warning = scoreWarning(o);
        if (warning != null) {
            LinearLayout warnRow = ui.row();
            warnRow.addView(ui.badge("Losing on scoreboard", Ui.NO, Ui.NO_SOFT));
            card.addView(warnRow, ui.margins(MATCH, WRAP, 0, 10, 0, 0));
            card.addView(ui.text(warning, 13.5f, Ui.NO), ui.margins(MATCH, WRAP, 0, 4, 0, 0));
        }
        return card;
    }

    private String aiSet = "Top picks";
    private int aiCount = 5;
    private boolean aiSkipRecent = true;
    private final java.util.Set<String> aiChosen = new java.util.LinkedHashSet<>();

    /** Single-market picks the AI could research, best first, filtered by the chosen set. */
    private List<Scanner.Opportunity> aiCandidates() {
        List<Scanner.Opportunity> list = new ArrayList<>();
        if (lastScan == null) return list;
        java.util.Set<String> seen = new java.util.HashSet<>();
        long cutoff = System.currentTimeMillis() - 6 * 3600_000L;
        Instant now = Instant.now();
        for (Scanner.Opportunity o : lastScan.opportunities) {
            if (o.market == null || o.kind == Scanner.Kind.AI || o.kind == Scanner.Kind.FREE_MONEY) continue;
            String ticker = o.market.optString("ticker");
            if (!seen.add(ticker)) continue;
            if (aiSkipRecent) {
                ClaudeResearch.Result existing = research(ticker);
                if (existing != null && existing.at > cutoff) continue;
            }
            Instant close = Scanner.closes(o.market);
            long hours = close == null ? Long.MAX_VALUE : Duration.between(now, close).toHours();
            switch (aiSet) {
                case "Closing today": if (hours > 24) continue; break;
                case "Closing this week": if (hours > 24 * 7) continue; break;
                case "Likely wins": if (o.kind != Scanner.Kind.NEAR_SURE) continue; break;
                case "Movers": if (o.kind != Scanner.Kind.MOVER) continue; break;
                case "Model edges": if (o.kind != Scanner.Kind.MODEL) continue; break;
                default: break;
            }
            list.add(o);
        }
        return list;
    }

    private void showAiPicker() {
        LinearLayout content = page(Ui.BG);
        backBar(content, null);
        content.addView(ui.headline("AI research", 34), ui.fillWithGap(4));
        content.addView(ui.text("Pick what the AI should dig into. It searches the news for each one and gives its own odds. "
                + "Billed to your Anthropic key.", 15, Ui.MUTED), ui.fillWithGap(14));
        if (lastScan == null) {
            content.addView(ui.text("Run a scan first so there's something to research.", 15, Ui.MUTED));
            return;
        }
        LinearLayout controls = ui.column();
        content.addView(controls, ui.fill());
        LinearLayout list = ui.column();
        content.addView(list, ui.fill());
        TextView go = ui.primaryButton("", Ui.ACCENT, () -> {});
        content.addView(go, ui.margins(MATCH, WRAP, 0, 14, 0, 0));
        Runnable[] draw = {null};
        Runnable preset = () -> {
            aiChosen.clear();
            for (Scanner.Opportunity o : aiCandidates()) {
                if (aiChosen.size() >= aiCount) break;
                aiChosen.add(o.market.optString("ticker"));
            }
        };
        draw[0] = () -> {
            controls.removeAllViews();
            list.removeAllViews();
            controls.addView(ui.strong("Which markets", 14, Ui.INK), ui.fillWithGap(6));
            HorizontalScrollView setScroll = new HorizontalScrollView(this);
            setScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout sets = ui.row();
            setScroll.addView(sets);
            for (String name : new String[]{"Top picks", "Closing today", "Closing this week", "Likely wins", "Movers", "Model edges"}) {
                sets.addView(ui.chip(name, name.equals(aiSet), () -> {
                    aiSet = name;
                    preset.run();
                    draw[0].run();
                }));
            }
            controls.addView(setScroll, ui.fillWithGap(12));
            controls.addView(ui.strong("How many", 14, Ui.INK), ui.fillWithGap(6));
            LinearLayout counts = ui.row();
            for (int n : new int[]{1, 3, 5, 10}) {
                counts.addView(ui.chip(String.valueOf(n), n == aiCount, () -> {
                    aiCount = n;
                    preset.run();
                    draw[0].run();
                }));
            }
            controls.addView(counts, ui.fillWithGap(10));
            CheckBox skip = new CheckBox(this);
            skip.setText("Skip ones researched in the last 6 hours");
            skip.setTextColor(Ui.INK);
            skip.setChecked(aiSkipRecent);
            skip.setOnCheckedChangeListener((v, on) -> {
                aiSkipRecent = on;
                preset.run();
                draw[0].run();
            });
            controls.addView(skip, ui.fillWithGap(10));

            List<Scanner.Opportunity> candidates = aiCandidates();
            list.addView(ui.text(candidates.isEmpty() ? "Nothing in this set right now. Try another one or scan again."
                    : "Checked ones get researched. Tick or untick any of them yourself.", 13.5f, Ui.MUTED), ui.fillWithGap(8));
            LinearLayout card = ui.card();
            int shown = 0;
            for (Scanner.Opportunity o : candidates) {
                if (shown++ >= 40) break;
                String ticker = o.market.optString("ticker");
                if (shown > 1) card.addView(ui.divider());
                LinearLayout row = ui.row();
                row.setPadding(0, ui.dp(6), 0, ui.dp(6));
                CheckBox box = new CheckBox(this);
                box.setChecked(aiChosen.contains(ticker));
                box.setContentDescription("Research " + o.title);
                row.addView(box);
                LinearLayout text = ui.column();
                TextView name = ui.text(o.title, 15, Ui.INK);
                name.setMaxLines(2);
                name.setEllipsize(TextUtils.TruncateAt.END);
                text.addView(name);
                text.addView(ui.text(o.kind.label + " · Kalshi " + pct(chance(o.market)) + " YES", 12.5f, Ui.MUTED));
                row.addView(text, ui.weight());
                View closing = closeBadge(Scanner.closes(o.market));
                if (closing != null) row.addView(closing, ui.margins(WRAP, WRAP, 6, 0, 0, 0));
                box.setOnCheckedChangeListener((v, on) -> {
                    if (on) aiChosen.add(ticker); else aiChosen.remove(ticker);
                    updateAiButton(go);
                });
                row.setOnClickListener(v -> box.toggle());
                card.addView(row, ui.fill());
            }
            if (!candidates.isEmpty()) list.addView(card, ui.fill());
            updateAiButton(go);
        };
        if (aiChosen.isEmpty()) preset.run();
        draw[0].run();
        go.setOnClickListener(v -> {
            List<Scanner.Opportunity> picks = new ArrayList<>();
            for (Scanner.Opportunity o : aiCandidates()) if (aiChosen.contains(o.market.optString("ticker"))) picks.add(o);
            if (picks.isEmpty()) {
                toast("Tick at least one market.");
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("Research " + picks.size() + " market" + (picks.size() == 1 ? "" : "s") + "?")
                    .setMessage("Estimated cost " + aiCostRange(picks.size()) + ", billed to your Anthropic account. "
                            + "It takes about a minute each; you can keep using the app.")
                    .setPositiveButton("Research", (d, w) -> {
                        aiChosen.clear();
                        runAiBatch(picks);
                        showTab(1);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        });
    }

    private void updateAiButton(TextView go) {
        int n = aiChosen.size();
        go.setText(n == 0 ? "Tick some markets" : "Research " + n + " (" + aiCostRange(n) + ")");
        go.setAlpha(n == 0 ? 0.5f : 1f);
    }

    private String aiCostRange(int markets) {
        boolean opus = ClaudeResearch.OPUS.equals(preferences.getString("ai.model", ClaudeResearch.OPUS));
        double low = (opus ? 0.10 : 0.05) * markets;
        double high = (opus ? 0.30 : 0.15) * markets;
        return "≈" + money(low) + "–" + money(high);
    }

    private void runAiBatch(List<Scanner.Opportunity> picks) {
        String key = vault.get(Vault.ANTHROPIC);
        String model = preferences.getString("ai.model", ClaudeResearch.OPUS);
        scanning = true;
        background.submit(() -> {
            double spent = 0;
            int done = 0;
            String failure = null;
            for (Scanner.Opportunity o : picks) {
                final int index = done + 1;
                main.post(() -> {
                    scanStatus = "AI researching " + index + " of " + picks.size() + ": " + o.title;
                    if (scanListener != null) scanListener.run();
                });
                try {
                    ClaudeResearch.Result result = ClaudeResearch.research(key, model, o.market, econContext(o.market));
                    spent += result.costDollars;
                    main.post(() -> {
                        saveResearch(o.market, result);
                        addAiOpportunity(o.market, result);
                    });
                } catch (Exception error) {
                    failure = ClaudeResearch.friendlyError(error);
                    if (error instanceof Http.Failure && ((Http.Failure) error).status == 401) break;
                }
                done++;
            }
            double total = spent;
            String problem = failure;
            main.post(() -> {
                scanning = false;
                edgeFilter = "All";
                toast(problem != null ? problem : "AI research done. Total cost about " + cents(total) + ".");
                if (scanListener != null) scanListener.run();
                if (problem == null && tab == 1) open(this::showAiResults);
            });
        });
    }

    // ---------------------------------------------------------------- watchlist

    private JSONObject saved() {
        try { return new JSONObject(preferences.getString("watchlist", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    private boolean watched(String ticker) {
        return saved().has(ticker);
    }

    private void saveWatch(JSONObject market) {
        JSONObject all = saved();
        try { all.put(market.optString("ticker"), market); } catch (Exception ignored) { return; }
        preferences.edit().putString("watchlist", all.toString()).apply();
    }

    private void toggleWatch(JSONObject market) {
        JSONObject all = saved();
        String ticker = market.optString("ticker");
        if (all.has(ticker)) {
            all.remove(ticker);
            preferences.edit().putString("watchlist", all.toString()).apply();
        } else {
            saveWatch(market);
        }
    }

    private JSONObject eventOf(JSONObject market) {
        String ticker = market.optString("event_ticker");
        for (JSONObject event : events) if (ticker.equals(event.optString("event_ticker"))) return event;
        if (lastScan != null) for (JSONObject event : lastScan.events) if (ticker.equals(event.optString("event_ticker"))) return event;
        return null;
    }

    // ---------------------------------------------------------------- AI results

    private List<String> researchedTickers() {
        List<String> tickers = new ArrayList<>();
        for (String key : preferences.getAll().keySet()) {
            if (key.startsWith("ai.") && !key.equals("ai.model")) tickers.add(key.substring(3));
        }
        return tickers;
    }

    private JSONObject knownMarket(String ticker) {
        String stored = preferences.getString("aimkt." + ticker, null);
        if (stored != null) {
            try { return new JSONObject(stored); } catch (Exception ignored) { /* fall through */ }
        }
        List<JSONObject> pool = new ArrayList<>(events);
        if (lastScan != null) pool.addAll(lastScan.events);
        for (JSONObject event : pool) {
            JSONArray markets = event.optJSONArray("markets");
            for (int i = 0; markets != null && i < markets.length(); i++) {
                JSONObject market = markets.optJSONObject(i);
                if (market != null && ticker.equals(market.optString("ticker"))) return market;
            }
        }
        return null;
    }

    private void showAiResults() {
        LinearLayout content = page(Ui.BG);
        backBar(content, null);
        content.addView(ui.headline("AI research", 34), ui.fillWithGap(4));
        content.addView(ui.text("Every market the AI has researched, newest first. Blue means the AI disagrees with "
                + "the market by 5+ points. Tap one for the full write-up and sources.", 15, Ui.MUTED), ui.fillWithGap(14));
        List<String> tickers = researchedTickers();
        List<ClaudeResearch.Result> results = new ArrayList<>();
        for (String ticker : tickers) results.add(research(ticker));
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < tickers.size(); i++) if (results.get(i) != null) order.add(i);
        order.sort((a, b) -> Long.compare(results.get(b).at, results.get(a).at));
        if (order.isEmpty()) {
            content.addView(ui.text("Nothing researched yet. Open a market and tap \"Ask AI to research\".", 15, Ui.MUTED));
            return;
        }
        double spent = 0;
        for (int i : order) spent += results.get(i).costDollars;
        content.addView(ui.text(order.size() + " researched · about " + money(spent) + " spent in total", 13, Ui.MUTED),
                ui.fillWithGap(12));
        for (int i : order) {
            String ticker = tickers.get(i);
            ClaudeResearch.Result r = results.get(i);
            LinearLayout slot = ui.column();
            content.addView(slot, ui.fillWithGap(12));
            JSONObject market = knownMarket(ticker);
            if (market != null) {
                if (Scanner.viewable(market)) slot.addView(aiResultCard(market, r));
            } else {
                slot.addView(loadingRow("Loading " + ticker + "…"));
                request(() -> client.market(ticker), loaded -> {
                    slot.removeAllViews();
                    if (Scanner.viewable(loaded)) slot.addView(aiResultCard(loaded, r));
                }, error -> {
                    slot.removeAllViews();
                    LinearLayout card = ui.card();
                    card.addView(ui.strong(ticker, 15, Ui.INK));
                    card.addView(ui.text("AI said " + pct(r.probabilityYes) + " YES. " + r.summary, 14, Ui.MUTED));
                    slot.addView(card);
                });
            }
        }
    }

    private View aiResultCard(JSONObject market, ClaudeResearch.Result r) {
        LinearLayout card = ui.clickableCard(() -> open(() -> showMarket(market, eventOf(market))));
        LinearLayout meta = ui.row();
        meta.addView(ui.text("Researched " + ago(r.at) + " · " + r.confidence + " confidence", 13, Ui.MUTED), ui.weight());
        View closing = closeBadge(Scanner.closes(market));
        if (closing != null) meta.addView(closing);
        card.addView(meta, ui.fillWithGap(6));
        String title = market.optString("title");
        String label = Scanner.label(market);
        TextView heading = ui.headline(label.equals(title) ? title : title + " · " + label, 18);
        heading.setMaxLines(3);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(heading, ui.fillWithGap(10));
        double marketYes = chance(market);
        double gap = r.probabilityYes - marketYes;
        boolean far = Math.abs(gap) >= 0.05;
        LinearLayout boxes = ui.row();
        boxes.addView(numberBox("Kalshi traders say", pct(marketYes), false), ui.weight());
        View spacer = new View(this);
        boxes.addView(spacer, new LinearLayout.LayoutParams(ui.dp(8), 1));
        boxes.addView(numberBox("The AI says", pct(r.probabilityYes), far), ui.weight());
        card.addView(boxes, ui.fillWithGap(4));
        String verdict = !far ? "Chance that YES happens · AI agrees with the market, no edge"
                : "Chance that YES happens · AI leans " + (gap > 0 ? "YES" : "NO") + " by " + Math.round(Math.abs(gap) * 100) + " points";
        card.addView(ui.text(verdict, 12.5f, far ? Ui.ACCENT : Ui.MUTED), ui.fillWithGap(10));
        TextView summary = ui.text(r.summary, 14.5f, 0xFF3A404C);
        summary.setMaxLines(5);
        summary.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(summary, ui.fill());
        String paper = paperStatus(market.optString("ticker"));
        if (paper != null) card.addView(ui.text(paper, 13, Ui.ACCENT), ui.margins(MATCH, WRAP, 0, 8, 0, 0));
        return card;
    }

    private String paperStatus(String ticker) {
        for (JSONObject bet : PaperRunner.bets(this)) {
            JSONArray legs = bet.optJSONArray("legs");
            if (legs == null || legs.length() != 1 || !ticker.equals(legs.optJSONObject(0).optString("ticker"))) continue;
            String side = bet.optString("side").toUpperCase(Locale.ROOT);
            String status = bet.optString("status");
            double result = bet.optDouble("payout", 0) - bet.optDouble("cost", 0);
            return "Paper bet: " + side + " · " + (status.equals("open") ? "open"
                    : status.equals("void") ? "refunded" : status + " " + signed(result));
        }
        return null;
    }

    // ---------------------------------------------------------------- scoreboard

    private void showScoreboard() {
        LinearLayout content = page(Ui.BG);
        int mine = generation;
        LinearLayout head = ui.row();
        head.addView(ui.headline("Scoreboard", 34), ui.weight());
        LinearLayout board = ui.column();
        boolean[] checking = {false};
        Runnable[] check = {null};
        head.addView(ui.roundIcon("ic_refresh", "Check results now", () -> check[0].run()));
        content.addView(head, ui.fillWithGap(4));
        content.addView(ui.text("Scanner and AI picks use a simulated budget of " + money(PaperRunner.stake(this))
                + " bet. When Kalshi settles it, it's graded here. This is how we find out if the edges are real "
                + "before any real money goes in.", 15, Ui.MUTED), ui.fillWithGap(14));
        content.addView(board, ui.fill());
        Runnable render = () -> renderScoreboard(board, checking[0]);
        check[0] = () -> {
            if (checking[0]) return;
            checking[0] = true;
            render.run();
            request(() -> PaperRunner.settle(this, client), settled -> {
                checking[0] = false;
                if (settled > 0) toast(settled + " bets graded");
                render.run();
            }, error -> {
                checking[0] = false;
                render.run();
            });
        };
        render.run();
        if (System.currentTimeMillis() - preferences.getLong("paper.lastCheck", 0) > 5 * 60_000L) check[0].run();
        // Redraw every 30s while this screen is up, so background grading shows without a tap.
        Runnable[] tick = {null};
        tick[0] = () -> {
            if (generation != mine) return;
            if (!checking[0]) render.run();
            main.postDelayed(tick[0], 30_000);
        };
        main.postDelayed(tick[0], 30_000);
    }

    private void renderScoreboard(LinearLayout board, boolean checking) {
        board.removeAllViews();
        List<JSONObject> bets = PaperRunner.bets(this);
        PaperBook.Stats stats = PaperBook.stats(bets);
        PaperBook.Group total = stats.total;
        long lastCheck = preferences.getLong("paper.lastCheck", 0);
        long lastScanAt = preferences.getLong("paper.lastScan", 0);
        String status = checking ? "Checking Kalshi for results…"
                : "Results checked " + (lastCheck == 0 ? "never" : ago(lastCheck))
                + " · picks logged " + (lastScanAt == 0 ? "never" : ago(lastScanAt));
        board.addView(ui.text(status, 13, Ui.MUTED), ui.fillWithGap(10));
        TextView accuracy = ui.text("Loading accuracy…", 14, Ui.INK);
        board.addView(accuracy, ui.fillWithGap(12));
        request(() -> {
            try (ForecastHistory h = new ForecastHistory(this)) { return h.summary(); }
        }, accuracy::setText, error -> accuracy.setText("Forecast history unavailable."));

        LinearLayout hero = ui.card();
        if (bets.isEmpty()) {
            hero.addView(ui.headline("No paper bets yet", 22), ui.fillWithGap(6));
            hero.addView(ui.text("Run a scan on Edges. Verified scanner picks and AI picks get logged here automatically. The app keeps "
                    + "scanning and grading about once an hour in the background, even when it's closed.", 15, Ui.MUTED),
                    ui.fillWithGap(12));
            hero.addView(ui.primaryButton("Scan now", Ui.ACCENT, () -> {
                startScan();
                showTab(1);
            }), ui.fill());
            board.addView(hero, ui.fillWithGap(14));
            return;
        }
        double pnl = total.pnl();
        hero.addView(ui.text("Paper profit so far", 14, Ui.MUTED));
        hero.addView(ui.big(total.settled == 0 ? "$0.00" : signed(pnl), 40, total.settled == 0 ? Ui.INK : pnl >= 0 ? Ui.YES : Ui.NO));
        String line = total.settled == 0 ? "Nothing has settled yet."
                : "Won " + total.wins + " of " + total.settled + " (" + pct(total.winRate()) + ") · "
                + signedPct(total.roi()) + " on " + money(total.staked) + " bet";
        hero.addView(ui.text(line, 15, Ui.INK), ui.fillWithGap(4));
        hero.addView(ui.text(total.open + " still open · " + money(total.openStake) + " riding", 14, Ui.MUTED),
                ui.fillWithGap(10));
        hero.addView(verdictBadgeRow(total), ui.fillWithGap(4));
        hero.addView(ui.text(PaperBook.verdictLine(total), 14, Ui.INK), ui.fill());
        board.addView(hero, ui.fillWithGap(18));

        groupSection(board, "By pick type", "Did each kind of pick make money, and did it beat the price we paid?",
                stats.byKind.values());
        groupSection(board, "AI vs no AI", "Picks where the AI gave odds, against picks without it.",
                stats.byAi.values());
        board.addView(aiEntry("AI picks on the scoreboard", "Each bet the AI weighed in on: its odds, the price, and how it did",
                this::showAiBets), ui.fillWithGap(10));
        if (!researchedTickers().isEmpty()) {
            board.addView(aiEntry("All AI research (" + researchedTickers().size() + ")",
                    "Everything the AI looked at, including ones with no edge", this::showAiResults), ui.fillWithGap(18));
        }

        board.addView(ui.headline("Are our odds honest?", 21), ui.fillWithGap(4));
        board.addView(ui.text("If we say 70%, those bets should win about 70% of the time. Needs 10+ settled per row to mean much.",
                14, Ui.MUTED), ui.fillWithGap(10));
        LinearLayout calibration = ui.card();
        boolean any = false;
        for (PaperBook.Group g : stats.calibration) {
            if (g.settled == 0) continue;
            any = true;
            LinearLayout row = ui.row();
            row.setPadding(0, ui.dp(6), 0, ui.dp(6));
            row.addView(ui.text("We said " + g.name, 15, Ui.INK), ui.weight());
            double gap = g.winRate() - g.ours();
            int color = g.settled < 10 ? Ui.MUTED : Math.abs(gap) <= 0.10 ? Ui.YES : Ui.NO;
            row.addView(ui.strong("won " + pct(g.winRate()) + " (" + g.wins + "/" + g.settled + ")", 15, color));
            calibration.addView(row, ui.fill());
        }
        if (!any) calibration.addView(ui.text("Fills in once bets settle.", 15, Ui.MUTED));
        if (total.settled > 0) {
            calibration.addView(ui.divider());
            String sharper = total.settled < PaperBook.MIN_SETTLED ? " Too few settled bets to compare yet."
                    : total.brierOurs() < total.brierMarket() - 0.005 ? " Our odds have been closer to what happened than Kalshi's price."
                    : total.brierOurs() > total.brierMarket() + 0.005 ? " Kalshi's price has been closer to what happened than our odds."
                    : " About even with Kalshi's price.";
            calibration.addView(ui.text(String.format(Locale.US, "Accuracy score (lower is better): ours %.3f · Kalshi's price %.3f.",
                    total.brierOurs(), total.brierMarket()) + sharper, 13.5f, Ui.MUTED), ui.margins(MATCH, WRAP, 0, 8, 0, 0));
        }
        board.addView(calibration, ui.fillWithGap(18));

        groupSection(board, "By category", null, stats.byCategory.values());

        List<JSONObject> open = new ArrayList<>();
        List<JSONObject> done = new ArrayList<>();
        for (JSONObject bet : bets) ("open".equals(bet.optString("status")) ? open : done).add(bet);
        open.sort((a, b) -> a.optString("close").compareTo(b.optString("close")));
        done.sort((a, b) -> Long.compare(b.optLong("settled"), a.optLong("settled")));
        betList(board, "Recently graded", done, 25);
        betList(board, "Open bets, closing soonest first", open, 40);

        board.addView(ui.outlineButton("Reset scoreboard", Ui.NO, Ui.NO_LINE, () ->
                new AlertDialog.Builder(this)
                        .setTitle("Wipe all paper bets?")
                        .setMessage("This deletes every logged pick and result. It can't be undone.")
                        .setPositiveButton("Wipe", (d, w) -> {
                            PaperRunner.clear(this);
                            renderScoreboard(board, false);
                        })
                        .setNegativeButton("Cancel", null)
                        .show()), ui.margins(MATCH, WRAP, 0, 8, 0, 0));
    }

    private View aiEntry(String title, String subtitle, Runnable screen) {
        LinearLayout entry = ui.clickableCard(() -> open(screen));
        LinearLayout row = ui.row();
        row.addView(ui.plainIcon("ic_sparkle", Ui.ACCENT, 22));
        LinearLayout text = ui.column();
        text.setPadding(ui.dp(10), 0, 0, 0);
        text.addView(ui.strong(title, 16, Ui.INK));
        text.addView(ui.text(subtitle, 13.5f, Ui.MUTED));
        row.addView(text, ui.weight());
        row.addView(ui.plainIcon("ic_chevron", Ui.MUTED, 20));
        entry.addView(row, ui.fill());
        return entry;
    }

    private void showAiBets() {
        LinearLayout content = page(Ui.BG);
        backBar(content, null);
        content.addView(ui.headline("AI picks", 34), ui.fillWithGap(4));
        content.addView(ui.text("Paper bets where the AI gave its odds. Tap one for the AI's full write-up and sources.",
                15, Ui.MUTED), ui.fillWithGap(14));
        List<JSONObject> bets = new ArrayList<>();
        for (JSONObject bet : PaperRunner.bets(this)) if (bet.has("aiYes")) bets.add(bet);
        bets.sort((a, b) -> Long.compare(b.optLong("opened"), a.optLong("opened")));
        if (bets.isEmpty()) {
            content.addView(ui.text("None yet. When the AI finds an edge (from \"Ask AI\" or \"Have the AI research\"), "
                    + "that pick gets a paper bet and shows up here.", 15, Ui.MUTED));
            return;
        }
        PaperBook.Stats stats = PaperBook.stats(bets);
        PaperBook.Group g = stats.total;
        content.addView(ui.text(g.settled == 0 ? bets.size() + " picks, none settled yet"
                : "Won " + g.wins + " of " + g.settled + " · " + signed(g.pnl()) + " · " + g.open + " open", 14, Ui.INK),
                ui.fillWithGap(12));
        for (JSONObject bet : bets) {
            JSONArray legs = bet.optJSONArray("legs");
            String ticker = legs == null || legs.length() == 0 ? "" : legs.optJSONObject(0).optString("ticker");
            LinearLayout card = ui.clickableCard(() -> {
                JSONObject market = knownMarket(ticker);
                if (market != null) {
                    open(() -> showMarket(market, eventOf(market)));
                    return;
                }
                request(() -> client.market(ticker), loaded -> open(() -> showMarket(loaded, eventOf(loaded))),
                        error -> toast("Couldn't load that market."));
            });
            LinearLayout top = ui.row();
            TextView name = ui.headline(bet.optString("title"), 17);
            name.setMaxLines(3);
            name.setEllipsize(TextUtils.TruncateAt.END);
            top.addView(name, ui.weight());
            String status = bet.optString("status");
            double cost = bet.optDouble("cost", 0);
            View badge;
            if (status.equals("open")) {
                badge = closeBadge(parseInstant(bet.optString("close")));
                if (badge == null) badge = ui.badge("Awaiting result", Ui.MUTED, Ui.SOFT);
            } else {
                double result = bet.optDouble("payout", 0) - cost;
                badge = ui.badge(status.equals("void") ? "Refunded" : (status.equals("won") ? "Won " : "Lost ") + signed(result),
                        status.equals("won") ? Ui.YES : status.equals("void") ? Ui.MUTED : Ui.NO,
                        status.equals("won") ? Ui.YES_SOFT : status.equals("void") ? Ui.SOFT : Ui.NO_SOFT);
            }
            top.addView(badge, ui.margins(WRAP, WRAP, 8, 0, 0, 0));
            card.addView(top, ui.fillWithGap(8));
            String side = bet.optString("side").toUpperCase(Locale.ROOT);
            card.addView(ui.text("AI said " + pct(bet.optDouble("aiYes")) + " YES · Kalshi priced " + side + " at "
                    + pct(bet.optDouble("marketProb")) + "\nPaper bet: " + side + " × " + bet.optInt("contracts")
                    + " for " + money(cost), 14, Ui.MUTED), ui.fill());
            ClaudeResearch.Result research = research(ticker);
            if (research != null && !research.summary.isEmpty()) {
                TextView why = ui.text(research.summary, 14, 0xFF3A404C);
                why.setMaxLines(3);
                why.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(why, ui.margins(MATCH, WRAP, 0, 8, 0, 0));
            }
            content.addView(card, ui.fillWithGap(12));
        }
    }

    private void groupSection(LinearLayout board, String title, String note, java.util.Collection<PaperBook.Group> groups) {
        board.addView(ui.headline(title, 21), ui.fillWithGap(note == null ? 10 : 4));
        if (note != null) board.addView(ui.text(note, 14, Ui.MUTED), ui.fillWithGap(10));
        LinearLayout card = ui.card();
        boolean first = true;
        for (PaperBook.Group g : groups) {
            if (g.settled == 0 && g.open == 0) continue;
            if (!first) card.addView(ui.divider());
            first = false;
            LinearLayout row = ui.column();
            row.setPadding(0, ui.dp(8), 0, ui.dp(8));
            LinearLayout top = ui.row();
            top.addView(ui.strong(g.name, 15.5f, Ui.INK), ui.weight());
            if (g.settled > 0) top.addView(ui.strong(signed(g.pnl()), 15.5f, g.pnl() >= 0 ? Ui.YES : Ui.NO));
            row.addView(top);
            String detail = g.settled == 0 ? g.open + " open, nothing settled yet"
                    : "Won " + g.wins + "/" + g.settled + " (" + pct(g.winRate()) + ") · price implied "
                    + pct(g.implied()) + " · " + signedPct(g.roi()) + (g.open > 0 ? " · " + g.open + " open" : "");
            row.addView(ui.text(detail, 13.5f, Ui.MUTED));
            if (g.settled > 0) row.addView(verdictBadgeRow(g), ui.margins(MATCH, WRAP, 0, 6, 0, 0));
            card.addView(row, ui.fill());
        }
        if (first) card.addView(ui.text("Nothing yet.", 15, Ui.MUTED));
        board.addView(card, ui.fillWithGap(18));
    }

    /** A colored chip with the honest call on a group: too early, beating the price, no edge, or losing. */
    private View verdictBadgeRow(PaperBook.Group g) {
        PaperBook.Verdict verdict = g.verdict();
        int fg, bg;
        switch (verdict) {
            case EDGE: fg = Ui.YES; bg = Ui.YES_SOFT; break;
            case LOSING: fg = Ui.NO; bg = Ui.NO_SOFT; break;
            default: fg = Ui.MUTED; bg = Ui.SOFT;
        }
        String label = verdict == PaperBook.Verdict.TOO_EARLY
                ? verdict.label + " (" + g.settled + "/" + PaperBook.MIN_SETTLED + ")" : verdict.label;
        LinearLayout row = ui.row();
        row.addView(ui.badge(label, fg, bg));
        return row;
    }

    private PaperBook.Stats boardStats;
    private long boardStatsAt;

    /** A warning if this kind of pick, or its category, has been losing money on the scoreboard. */
    private String scoreWarning(Scanner.Opportunity o) {
        if (o.kind == Scanner.Kind.MOVER) return null;
        if (boardStats == null || System.currentTimeMillis() - boardStatsAt > 60_000) {
            boardStats = PaperBook.stats(PaperRunner.bets(this));
            boardStatsAt = System.currentTimeMillis();
        }
        return PaperBook.warning(boardStats, PaperBook.kindKey(o), PaperBook.categoryOf(o));
    }

    private void betList(LinearLayout board, String title, List<JSONObject> bets, int limit) {
        if (bets.isEmpty()) return;
        board.addView(ui.headline(title, 21), ui.fillWithGap(10));
        LinearLayout card = ui.card();
        for (int i = 0; i < Math.min(limit, bets.size()); i++) {
            JSONObject bet = bets.get(i);
            if (i > 0) card.addView(ui.divider());
            LinearLayout row = ui.column();
            row.setPadding(0, ui.dp(8), 0, ui.dp(8));
            LinearLayout top = ui.row();
            TextView name = ui.text(bet.optString("title"), 15, Ui.INK);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            top.addView(name, ui.weight());
            String status = bet.optString("status");
            double cost = bet.optDouble("cost", 0);
            if (status.equals("open")) {
                View closing = closeBadge(parseInstant(bet.optString("close")));
                if (closing != null) top.addView(closing, ui.margins(WRAP, WRAP, 8, 0, 0, 0));
            } else {
                double result = bet.optDouble("payout", 0) - cost;
                int fg = status.equals("won") ? Ui.YES : status.equals("void") ? Ui.MUTED : Ui.NO;
                int bg = status.equals("won") ? Ui.YES_SOFT : status.equals("void") ? Ui.SOFT : Ui.NO_SOFT;
                top.addView(ui.badge(status.equals("void") ? "Refunded" : signed(result), fg, bg), ui.margins(WRAP, WRAP, 8, 0, 0, 0));
            }
            row.addView(top);
            JSONArray legs = bet.optJSONArray("legs");
            String side = bet.optString("side").toUpperCase(Locale.ROOT);
            String what = legs != null && legs.length() > 1 ? side + " on all " + legs.length() + " outcomes"
                    : side + (legs != null && legs.length() == 1 ? " · " + legs.optJSONObject(0).optString("label") : "");
            String detail = what + " · " + bet.optInt("contracts") + " × for " + money(cost) + " · "
                    + PaperBook.kindLabel(bet.optString("kind"))
                    + (bet.has("ourProb") && !bet.optString("kind").startsWith("FREE")
                    ? " · we said " + pct(bet.optDouble("ourProb")) : "")
                    + (bet.has("aiYes") ? " · AI " + pct(bet.optDouble("aiYes")) + " YES" : "");
            row.addView(ui.text(detail, 13, Ui.MUTED));
            card.addView(row, ui.fill());
        }
        if (bets.size() > limit) card.addView(ui.text("+" + (bets.size() - limit) + " more", 13, Ui.MUTED));
        board.addView(card, ui.fillWithGap(18));
    }

    private static Instant parseInstant(String value) {
        try { return Instant.parse(value); } catch (RuntimeException e) { return null; }
    }

    private static String signedPct(double share) {
        if (Double.isNaN(share)) return "—";
        return (share < 0 ? "−" : "+") + Math.round(Math.abs(share) * 100) + "%";
    }

    private void showWatchlist() {
        LinearLayout content = page(Ui.BG);
        content.addView(ui.headline("Watchlist", 34), ui.fillWithGap(14));
        JSONObject all = saved();
        if (all.length() == 0) {
            LinearLayout card = ui.card();
            card.addView(ui.headline("Nothing saved yet", 20), ui.fillWithGap(6));
            card.addView(ui.text("Open any market and tap the star to keep an eye on it here.", 15, Ui.MUTED));
            content.addView(card, ui.fill());
            return;
        }
        List<String> tickers = new ArrayList<>();
        for (Iterator<String> keys = all.keys(); keys.hasNext(); ) tickers.add(keys.next());
        for (String ticker : tickers) {
            LinearLayout slot = ui.column();
            content.addView(slot, ui.fillWithGap(12));
            renderWatchCard(slot, all.optJSONObject(ticker));
            request(() -> client.market(ticker), fresh -> {
                saveWatch(fresh);
                renderWatchCard(slot, fresh);
            }, error -> { /* keep the saved quote */ });
        }
    }

    private void renderWatchCard(LinearLayout slot, JSONObject market) {
        slot.removeAllViews();
        if (!Scanner.viewable(market)) return;
        LinearLayout card = ui.clickableCard(() -> open(() -> showMarket(market, null)));
        card.addView(ui.text(Scanner.until(Scanner.closes(market)), 13, Ui.MUTED), ui.fillWithGap(4));
        card.addView(ui.headline(market.optString("title"), 18), ui.fillWithGap(8));
        LinearLayout row = ui.row();
        LinearLayout left = ui.column();
        left.addView(ui.text(Scanner.label(market), 15, Ui.INK));
        left.addView(ui.shareBar(chance(market), Ui.YES));
        row.addView(left, ui.weight());
        row.addView(ui.pill(pct(chance(market)), true));
        Double model = modelChance(market);
        if (model != null) row.addView(ui.badge("Model " + pct(model), Ui.ACCENT, Ui.ACCENT_SOFT), ui.margins(WRAP, WRAP, 8, 0, 0, 0));
        card.addView(row, ui.fill());
        slot.addView(card, ui.fill());
    }

    // ---------------------------------------------------------------- settings

    private void showSettings() {
        LinearLayout content = page(Ui.BG);
        content.addView(ui.headline("Settings", 34), ui.fillWithGap(16));

        LinearLayout keys = ui.card();
        keys.addView(ui.headline("API keys", 20), ui.fillWithGap(4));
        keys.addView(ui.text("Saved encrypted on this phone only. They never leave it except to call that service.",
                14, Ui.MUTED), ui.fillWithGap(8));
        keyRow(keys, Vault.ANTHROPIC, "Anthropic (AI research)", "Lets the AI search the news and give odds. console.anthropic.com");
        keyRow(keys, Vault.FRED, "FRED", "Inflation, jobs, Fed rate, GDP, gas data");
        keyRow(keys, Vault.EIA, "EIA", "Weekly US gas prices");
        keyRow(keys, Vault.BLS, "BLS", "Inflation and unemployment (backup source)");
        content.addView(keys, ui.fillWithGap(14));

        LinearLayout ai = ui.card();
        ai.addView(ui.headline("AI model", 20), ui.fillWithGap(4));
        ai.addView(ui.text("Opus is the sharpest. Sonnet costs about half as much per lookup.", 14, Ui.MUTED), ui.fillWithGap(10));
        LinearLayout modelChips = ui.row();
        ai.addView(modelChips, ui.fill());
        Runnable[] drawModels = {null};
        drawModels[0] = () -> {
            modelChips.removeAllViews();
            String chosen = preferences.getString("ai.model", ClaudeResearch.OPUS);
            modelChips.addView(ui.chip("Opus 5.5", chosen.equals(ClaudeResearch.OPUS), () -> {
                preferences.edit().putString("ai.model", ClaudeResearch.OPUS).apply();
                drawModels[0].run();
            }));
            modelChips.addView(ui.chip("Sonnet 5.5", chosen.equals(ClaudeResearch.SONNET), () -> {
                preferences.edit().putString("ai.model", ClaudeResearch.SONNET).apply();
                drawModels[0].run();
            }));
        };
        drawModels[0].run();
        content.addView(ai, ui.fillWithGap(14));

        LinearLayout scan = ui.card();
        scan.addView(ui.headline("Scanner", 20), ui.fillWithGap(4));
        scan.addView(ui.text("How far ahead to look for likely wins that settle soon.", 14, Ui.MUTED), ui.fillWithGap(10));
        LinearLayout dayChips = ui.row();
        scan.addView(dayChips, ui.fillWithGap(12));
        Runnable[] drawDays = {null};
        drawDays[0] = () -> {
            dayChips.removeAllViews();
            int chosen = Math.min(7, preferences.getInt("scan.days", 7));
            for (int days : new int[]{1, 3, 7}) {
                dayChips.addView(ui.chip(days + " days", days == chosen, () -> {
                    preferences.edit().putInt("scan.days", days).apply();
                    drawDays[0].run();
                }));
            }
        };
        drawDays[0].run();
        Switch weatherSwitch = new Switch(this);
        weatherSwitch.setText("Run the weather model during scans");
        weatherSwitch.setTextSize(15);
        weatherSwitch.setTextColor(Ui.INK);
        weatherSwitch.setChecked(preferences.getBoolean("scan.weather", true));
        weatherSwitch.setOnCheckedChangeListener((v, on) -> preferences.edit().putBoolean("scan.weather", on).apply());
        scan.addView(weatherSwitch, ui.fillWithGap(12));
        scan.addView(ui.strong("Categories to scan", 14, Ui.INK), ui.fillWithGap(2));
        scan.addView(ui.text("Dark = included. Leaving some out makes scans faster.", 13, Ui.MUTED), ui.fillWithGap(8));
        LinearLayout categoryRows = ui.column();
        Runnable[] drawCategories = {null};
        drawCategories[0] = () -> {
            categoryRows.removeAllViews();
            java.util.Set<String> skip = Scanner.skipSet(preferences.getString("scan.skip", "Crypto"));
            LinearLayout row = null;
            for (int i = 0; i < Scanner.CATEGORIES.length; i++) {
                if (i % 3 == 0) {
                    row = ui.row();
                    categoryRows.addView(row, ui.fillWithGap(8));
                }
                String name = Scanner.CATEGORIES[i];
                String shortName = name.equals("Climate and Weather") ? "Weather" : name.equals("Science and Technology") ? "Sci & Tech" : name;
                row.addView(ui.chip(shortName, !skip.contains(name), () -> {
                    java.util.Set<String> now = Scanner.skipSet(preferences.getString("scan.skip", "Crypto"));
                    if (!now.remove(name)) now.add(name);
                    preferences.edit().putString("scan.skip", Scanner.skipString(now)).apply();
                    drawCategories[0].run();
                }));
            }
        };
        drawCategories[0].run();
        scan.addView(categoryRows, ui.fill());
        content.addView(scan, ui.fillWithGap(14));

        LinearLayout paper = ui.card();
        paper.addView(ui.headline("Paper trading", 20), ui.fillWithGap(4));
        paper.addView(ui.text("Logs every scanner pick as a fake bet and grades it when it settles. "
                + "Runs about once an hour in the background. Uses market and configured data feeds, never your AI key.", 14, Ui.MUTED), ui.fillWithGap(8));
        Switch paperSwitch = new Switch(this);
        paperSwitch.setText("Log picks and grade them in the background");
        paperSwitch.setTextSize(15);
        paperSwitch.setTextColor(Ui.INK);
        paperSwitch.setChecked(preferences.getBoolean("paper.on", true));
        paperSwitch.setOnCheckedChangeListener((v, on) -> {
            preferences.edit().putBoolean("paper.on", on).apply();
            try { PaperRunner.schedule(this); } catch (RuntimeException ignored) { /* nothing to do */ }
        });
        paper.addView(paperSwitch, ui.fillWithGap(10));
        paper.addView(ui.text("Fake bet size per pick", 14, Ui.INK), ui.fillWithGap(6));
        LinearLayout stakeChips = ui.row();
        Runnable[] drawStake = {null};
        drawStake[0] = () -> {
            stakeChips.removeAllViews();
            float chosen = preferences.getFloat("paper.stake", 20f);
            for (int dollars : new int[]{5, 10, 20, 25, 100}) {
                stakeChips.addView(ui.chip("$" + dollars, Math.abs(chosen - dollars) < 0.01, () -> {
                    preferences.edit().putFloat("paper.stake", dollars).apply();
                    drawStake[0].run();
                }));
            }
        };
        drawStake[0].run();
        paper.addView(stakeChips, ui.fill());
        content.addView(paper, ui.fillWithGap(14));

        LinearLayout feed = ui.card();
        feed.addView(ui.headline("Weekly forecasts", 20));
        feed.addView(ui.text("Optional private HTTPS server for additional models. Leave blank for local scans. No API keys are sent.", 14, Ui.MUTED));
        EditText address = new EditText(this);
        address.setSingleLine(true);
        address.setHint("https://your-private-host");
        address.setText(preferences.getString("weekly.feed", ""));
        feed.addView(address, ui.fill());
        feed.addView(ui.outlineButton("Save forecast server", Ui.ACCENT, Ui.ACCENT_SOFT, () -> {
            String value = address.getText().toString().trim().replaceAll("/+$", "");
            Uri uri = Uri.parse(value);
            if (!value.isEmpty() && (!"https".equals(uri.getScheme()) || uri.getHost() == null ||
                    uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null)) {
                toast("Use a private HTTPS address without credentials.");
                return;
            }
            preferences.edit().putString("weekly.feed", value).apply();
            toast("Forecast settings saved");
        }), ui.fill());
        content.addView(feed, ui.fillWithGap(14));
        LinearLayout cashCard = ui.card();
        cashCard.addView(ui.headline("Planning cash", 20), ui.fillWithGap(4));
        cashCard.addView(ui.text("Used by the trade planner to size bets.", 14, Ui.MUTED), ui.fillWithGap(8));
        LinearLayout cashRow = ui.row();
        EditText amount = new EditText(this);
        amount.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        amount.setText(cash().toPlainString());
        amount.setTextSize(16);
        amount.setContentDescription("Planning cash in dollars");
        cashRow.addView(amount, ui.weight());
        cashRow.addView(ui.chip("Save", false, () -> {
            try {
                BigDecimal value = new BigDecimal(amount.getText().toString()).setScale(2, java.math.RoundingMode.HALF_UP);
                if (value.signum() < 0 || value.compareTo(new BigDecimal("1000000")) > 0) throw new ArithmeticException();
                preferences.edit().putString("cash", value.toPlainString()).apply();
                hideKeyboard(amount);
                toast("Saved");
            } catch (RuntimeException e) {
                toast("Enter an amount from $0 to $1,000,000");
            }
        }));
        cashCard.addView(cashRow, ui.fill());
        content.addView(cashCard, ui.fillWithGap(14));

        content.addView(ui.text("MarketEdge reads public Kalshi prices and never places trades: you buy in the Kalshi app. "
                + "Everything here is a lead to check, not financial advice.", 13, Ui.MUTED), ui.fill());
    }

    private void keyRow(LinearLayout target, String id, String name, String purpose) {
        target.addView(ui.divider());
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(12), 0, ui.dp(12));
        LinearLayout text = ui.column();
        text.addView(ui.strong(name, 16, Ui.INK));
        text.addView(ui.text(purpose, 13.5f, Ui.MUTED));
        row.addView(text, ui.weight());
        boolean has = vault.has(id);
        row.addView(ui.badge(has ? "Saved" : "Add", has ? Ui.YES : Ui.ACCENT, has ? Ui.YES_SOFT : Ui.ACCENT_SOFT),
                ui.margins(WRAP, WRAP, 8, 0, 0, 0));
        ui.clickable(row, ui.shape(Ui.SURFACE, 0, 0), () -> keyDialog(id, name));
        target.addView(row, ui.fill());
    }

    private void keyDialog(String id, String name) {
        LinearLayout box = ui.column();
        box.setPadding(ui.dp(22), ui.dp(8), ui.dp(22), 0);
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setHint(vault.has(id) ? "Paste a new key to replace it" : "Paste your " + name + " key");
        field.setSingleLine();
        field.setTypeface(Typeface.MONOSPACE);
        box.addView(field, ui.fill());
        TextView note = ui.text("", 14, Ui.MUTED);
        box.addView(note, ui.fill());
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(name)
                .setView(box)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null);
        if (vault.has(id)) builder.setNeutralButton("Remove", (d, w) -> {
            vault.remove(id);
            aiCache.clear();
            show(this::showSettings);
        });
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = field.getText().toString().trim();
            if (value.length() < 8 || value.contains(" ")) {
                note.setText("That doesn't look like a key.");
                return;
            }
            note.setText("Checking the key…");
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            network.submit(() -> {
                String message;
                boolean ok;
                try {
                    message = id.equals(Vault.ANTHROPIC) ? testAnthropic(value) : EconData.test(id, value);
                    ok = true;
                } catch (Http.Failure failure) {
                    ok = failure.status != 401 && failure.status != 403;
                    message = ok ? "Saved, but the service answered HTTP " + failure.status + ". It may be busy."
                            : "The service rejected that key.";
                } catch (Exception error) {
                    ok = true;
                    message = "Saved. Couldn't test it right now (no connection?).";
                }
                boolean save = ok;
                String text = message;
                main.post(() -> {
                    if (save && vault.put(id, value)) {
                        toast(text);
                        dialog.dismiss();
                        show(this::showSettings);
                    } else {
                        note.setText(save ? "Couldn't store the key on this phone." : text);
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                    }
                });
            });
        }));
        dialog.show();
    }

    /** Lists models: a free call that proves the key works. */
    private static String testAnthropic(String key) throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("x-api-key", key);
        headers.put("anthropic-version", "2026-10-21");
        Http.getJson("https://api.anthropic.com/v1/models?limit=1", headers);
        return "Anthropic key works.";
    }

    // ---------------------------------------------------------------- helpers

    private View loadingRow(String message) {
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(16), 0, ui.dp(16));
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(Ui.ACCENT));
        row.addView(spinner, new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
        TextView text = ui.text(message, 15, Ui.MUTED);
        text.setPadding(ui.dp(10), 0, 0, 0);
        row.addView(text);
        return row;
    }

    private View errorCard(String title, String message, Runnable retry) {
        LinearLayout card = ui.card();
        card.addView(ui.headline(title, 19), ui.fillWithGap(4));
        card.addView(ui.text(message, 15, Ui.MUTED), ui.fillWithGap(12));
        card.addView(ui.outlineButton("Try again", Ui.INK, 0xFFDCDFE5, retry), ui.fill());
        return card;
    }

    /** Market's YES chance: bid/ask midpoint, else last trade, else ask. */
    static double chance(JSONObject market) {
        BigDecimal bid = KalshiClient.price(market, "yes_bid");
        BigDecimal ask = KalshiClient.price(market, "yes_ask");
        if (bid != null && ask != null && ask.compareTo(bid) >= 0) return (bid.doubleValue() + ask.doubleValue()) / 2;
        BigDecimal last = KalshiClient.anyPrice(market, "last_price");
        if (last != null && last.signum() > 0) return last.doubleValue();
        if (ask != null) return ask.doubleValue();
        return bid == null ? 0 : bid.doubleValue();
    }

    private static String pct(double share) {
        if (Double.isNaN(share)) return "—";
        long value = Math.round(share * 100);
        if (value == 0 && share > 0) return "<1%";
        if (value == 100 && share < 1) return ">99%";
        return value + "%";
    }

    private static String cents(double dollars) {
        return Math.round(dollars * 100) + "¢";
    }

    private static String money(double dollars) {
        return NumberFormat.getCurrencyInstance(Locale.US).format(dollars);
    }

    private static String signed(double dollars) {
        return (dollars < 0 ? "−" : "+") + money(Math.abs(dollars));
    }

    private static String compact(double value) {
        if (value >= 1e6) return String.format(Locale.US, "%.1fM", value / 1e6);
        if (value >= 1e3) return String.format(Locale.US, "%.1fK", value / 1e3);
        return String.format(Locale.US, "%.0f", value);
    }

    private static String priceText(JSONObject market, String key) {
        BigDecimal value = KalshiClient.price(market, key);
        return value == null ? "—" : cents(value.doubleValue());
    }

    private static String localTime(String iso) {
        try {
            return DateTimeFormatter.ofPattern("EEE MMM d, h:mm a", Locale.US).withZone(ZoneId.systemDefault())
                    .format(Instant.parse(iso));
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    private static String ago(long millis) {
        long minutes = (System.currentTimeMillis() - millis) / 60000;
        if (minutes < 1) return "just now";
        if (minutes < 60) return minutes + " min ago";
        if (minutes < 48 * 60) return (minutes / 60) + "h ago";
        return (minutes / 1440) + " days ago";
    }

    private BigDecimal cash() {
        try { return new BigDecimal(preferences.getString("cash", "1000.00")); } catch (RuntimeException e) { return new BigDecimal("1000.00"); }
    }

    private void hideKeyboard(View view) {
        InputMethodManager keyboard = getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(view.getWindowToken(), 0);
    }
}
