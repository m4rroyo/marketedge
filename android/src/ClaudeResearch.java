package com.marketedge.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Asks Claude to research one market on the web and give its own odds.
 * Raw HTTPS because this app is built without Gradle, so the Java SDK and its
 * dependencies (OkHttp, Jackson, Kotlin) can't be bundled.
 */
final class ClaudeResearch {
    static final String OPUS = "claude-opus-5-5";
    static final String SONNET = "claude-sonnet-5-5";
    private static final String ENDPOINT = "https://api.anthropic.com/v1/messages";

    static final class Result {
        double probabilityYes;
        String confidence = "low";
        String summary = "";
        final List<String> keyPoints = new ArrayList<>();
        final List<String> sources = new ArrayList<>();
        String model;
        double costDollars;
        long at;

        JSONObject toJson() throws Exception {
            return new JSONObject().put("p", probabilityYes).put("confidence", confidence).put("summary", summary)
                    .put("points", new JSONArray(keyPoints)).put("sources", new JSONArray(sources))
                    .put("model", model).put("cost", costDollars).put("at", at);
        }

        static Result fromJson(JSONObject json) {
            Result result = new Result();
            result.probabilityYes = json.optDouble("p");
            result.confidence = json.optString("confidence", "low");
            result.summary = json.optString("summary");
            JSONArray points = json.optJSONArray("points");
            for (int i = 0; points != null && i < points.length(); i++) result.keyPoints.add(points.optString(i));
            JSONArray sources = json.optJSONArray("sources");
            for (int i = 0; sources != null && i < sources.length(); i++) result.sources.add(sources.optString(i));
            result.model = json.optString("model");
            result.costDollars = json.optDouble("cost", 0);
            result.at = json.optLong("at");
            return result;
        }
    }

    private static final String SYSTEM = "You are a careful prediction-market analyst. You research one Kalshi "
            + "market and estimate the probability that it resolves YES under its exact settlement rules. "
            + "Search the web for the latest news, official data and schedules that bear on the outcome. "
            + "Weigh base rates and how much time is left. Treat the market price as one input, not the answer, "
            + "and don't move your number toward it just to agree. Be calibrated: say low confidence when the "
            + "evidence is thin. Write the summary for a casual reader in two or three plain sentences. "
            + "Finish with only a JSON object, no other text after it, in exactly this shape: "
            + "{\"probability_yes\": <number 0-100>, \"confidence\": \"low\"|\"medium\"|\"high\", "
            + "\"summary\": \"...\", \"key_points\": [\"...\", \"...\"], \"sources\": [\"https://...\"]}";

    static Result research(String apiKey, String model, JSONObject market) throws Exception {
        return research(apiKey, model, market, null);
    }

    /** context: official data the app already pulled (FRED/EIA/BLS), given to the AI as a starting point. */
    static Result research(String apiKey, String model, JSONObject market, String context) throws Exception {
        String prompt = "Today is " + LocalDate.now() + ".\n\nMarket: " + market.optString("title")
                + "\nOutcome being priced (YES): " + Scanner.label(market)
                + "\nTicker: " + market.optString("ticker")
                + "\nCloses: " + market.optString("close_time")
                + "\nRules: " + market.optString("rules_primary") + " " + market.optString("rules_secondary")
                + "\nCurrent prices: YES ask " + price(market, "yes_ask") + ", NO ask " + price(market, "no_ask")
                + " (a price of 62¢ means the market gives about 62%).\n\n"
                + (context == null || context.isEmpty() ? "" : context + "\nThese numbers come straight from the official "
                + "source. Check whether anything newer has come out, and mind that Kalshi's settlement source may differ "
                + "(for example AAA rather than EIA for gas).\n\n")
                + "Research it and give your probability that this resolves YES.";
        JSONArray messages = new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt));
        Map<String, String> headers = new HashMap<>();
        headers.put("x-api-key", apiKey);
        headers.put("anthropic-version", "2026-10-21");
        headers.put("anthropic-beta", "server-side-fallback-2026-07-01");
        String container = null;
        JSONObject response = null;
        double cost = 0;
        for (int turn = 0; turn < 4; turn++) {
            JSONObject body = new JSONObject()
                    .put("model", model)
                    .put("max_tokens", 16000)
                    .put("fallbacks", "default")
                    .put("output_config", new JSONObject().put("effort", "medium"))
                    .put("system", SYSTEM)
                    .put("tools", new JSONArray().put(new JSONObject()
                            .put("type", "web_search_20260318").put("name", "web_search").put("max_uses", 5)))
                    .put("messages", messages);
            if (container != null) body.put("container", container);
            response = Http.postJson(ENDPOINT, headers, body, 240000);
            cost += cost(model, response.optJSONObject("usage"));
            JSONObject box = response.optJSONObject("container");
            if (box != null && !box.optString("id").isEmpty()) container = box.optString("id");
            if (!"pause_turn".equals(response.optString("stop_reason"))) break;
            messages.put(new JSONObject().put("role", "assistant").put("content", response.optJSONArray("content")));
        }
        if (response == null) throw new IllegalStateException("No response");
        if ("refusal".equals(response.optString("stop_reason"))) {
            throw new IllegalStateException("Claude declined to research this market.");
        }
        StringBuilder text = new StringBuilder();
        JSONArray content = response.optJSONArray("content");
        for (int i = 0; content != null && i < content.length(); i++) {
            JSONObject block = content.optJSONObject(i);
            if (block != null && "text".equals(block.optString("type"))) text.append(block.optString("text"));
        }
        JSONObject answer = lastJsonObject(text.toString());
        if (answer == null || !answer.has("probability_yes")) {
            throw new IllegalStateException("Claude's answer didn't include odds. Try again.");
        }
        Result result = new Result();
        result.probabilityYes = Math.max(0, Math.min(100, answer.optDouble("probability_yes"))) / 100.0;
        String confidence = answer.optString("confidence", "low").toLowerCase(Locale.ROOT);
        result.confidence = confidence.equals("high") || confidence.equals("medium") ? confidence : "low";
        result.summary = answer.optString("summary");
        JSONArray points = answer.optJSONArray("key_points");
        for (int i = 0; points != null && i < points.length() && i < 6; i++) result.keyPoints.add(points.optString(i));
        JSONArray sources = answer.optJSONArray("sources");
        for (int i = 0; sources != null && i < sources.length() && i < 6; i++) {
            String url = sources.optString(i);
            if (url.startsWith("https://") || url.startsWith("http://")) result.sources.add(url);
        }
        result.model = response.optString("model", model);
        result.costDollars = cost;
        result.at = System.currentTimeMillis();
        return result;
    }

    /** Rough cost from the usage block: token prices plus $10 per 1,000 searches. */
    private static double cost(String model, JSONObject usage) {
        if (usage == null) return 0;
        boolean opus = model.startsWith("claude-opus");
        double inRate = opus ? 4.0 : 2.0, outRate = opus ? 20.0 : 10.0;
        double input = usage.optDouble("input_tokens", 0) + usage.optDouble("cache_creation_input_tokens", 0) * 1.25
                + usage.optDouble("cache_read_input_tokens", 0) * 0.1;
        double output = usage.optDouble("output_tokens", 0);
        JSONObject server = usage.optJSONObject("server_tool_use");
        double searches = server == null ? 0 : server.optDouble("web_search_requests", 0);
        return input / 1e6 * inRate + output / 1e6 * outRate + searches * 0.01;
    }

    private static String price(JSONObject market, String side) {
        BigDecimal value = KalshiClient.price(market, side);
        return value == null ? "none" : Math.round(value.doubleValue() * 100) + "¢";
    }

    /** Finds the last balanced {...} block in the text and parses it. */
    static JSONObject lastJsonObject(String text) {
        int end = text.lastIndexOf('}');
        while (end >= 0) {
            int depth = 0;
            boolean inString = false;
            for (int i = end; i >= 0; i--) {
                char c = text.charAt(i);
                if (c == '"' && (i == 0 || text.charAt(i - 1) != '\\')) inString = !inString;
                if (inString) continue;
                if (c == '}') depth++;
                if (c == '{' && --depth == 0) {
                    try {
                        return new JSONObject(text.substring(i, end + 1));
                    } catch (Exception ignored) {
                        break;
                    }
                }
            }
            end = text.lastIndexOf('}', end - 1);
        }
        return null;
    }

    static String friendlyError(Exception error) {
        if (error instanceof Http.Failure) {
            int status = ((Http.Failure) error).status;
            if (status == 401) return "Anthropic didn't accept that API key. Check it in Settings.";
            if (status == 429) return "Too many requests or out of credit on your Anthropic account. Try again shortly.";
            if (status == 400 && ((Http.Failure) error).body.contains("credit")) {
                return "Your Anthropic account is out of credit. Add some at console.anthropic.com.";
            }
            return "Anthropic returned an error (HTTP " + status + "). Try again in a minute.";
        }
        String message = error.getMessage();
        return message == null ? "Research failed. Check your connection." : message;
    }
}
