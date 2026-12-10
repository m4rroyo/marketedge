package com.marketedge.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.json.JSONObject;

/** Minimal HTTPS JSON helper shared by Kalshi, data sources and the AI research call. */
final class Http {
    static final class Failure extends IOException {
        final int status;
        final String body;

        Failure(int status, String body) {
            super("HTTP " + status);
            this.status = status;
            this.body = body;
        }
    }

    static JSONObject getJson(String address, Map<String, String> headers) throws Exception {
        return send("GET", address, headers, null, 15000, 30000);
    }

    static JSONObject postJson(String address, Map<String, String> headers, JSONObject body, int readTimeoutMs)
            throws Exception {
        return send("POST", address, headers, body.toString(), 15000, readTimeoutMs);
    }

    private static JSONObject send(String method, String address, Map<String, String> headers, String body,
                                   int connectTimeout, int readTimeout) throws Exception {
        if (!address.startsWith("https://")) throw new IOException("Only HTTPS is allowed");
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(connectTimeout);
        connection.setReadTimeout(readTimeout);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "MarketEdge Android/1.0");
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                connection.setRequestProperty(header.getKey(), header.getValue());
            }
        }
        try {
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String text = stream == null ? "" : read(stream);
            if (status != 200) throw new Failure(status, text);
            return new JSONObject(text);
        } finally {
            connection.disconnect();
        }
    }

    private static String read(InputStream input) throws IOException {
        try (InputStream in = input; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (bytes.size() + count > 16_000_000) throw new IOException("Response too large");
                bytes.write(buffer, 0, count);
            }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
