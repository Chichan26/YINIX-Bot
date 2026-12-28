package net.yinix.network.yuna;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native Gemini API client with Grounding with Google Search (tools: [{google_search: {}}]).
 */
public final class GeminiGroundingProvider {
    private static final Pattern TEXT_PATTERN = Pattern.compile("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern CHUNK_PATTERN = Pattern.compile("\"uri\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"title\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern QUERIES_PATTERN = Pattern.compile("\"webSearchQueries\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL);
    private static final Pattern QUOTED_STR = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"");

    private final String apiKey;
    private final String model;
    private final Logger logger;
    private final HttpClient http;

    public GeminiGroundingProvider(String apiKey, String model, Logger logger) {
        this.apiKey = apiKey;
        this.model = model;
        this.logger = logger;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    public CompletableFuture<String> searchAndAnswer(String systemPrompt, String userPrompt) {
        if (apiKey == null || apiKey.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Missing AI API key"));
        }
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent?key=" + apiKey;
        String payload = "{\"systemInstruction\":{\"parts\":[{\"text\":" + jsonEscape(systemPrompt) + "}]}," +
                "\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":" + jsonEscape(userPrompt) + "}]}]," +
                "\"tools\":[{\"google_search\":{}}]}";

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        long startNs = System.nanoTime();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    long ms = (System.nanoTime() - startNs) / 1_000_000L;
                    int status = resp.statusCode();
                    if (status < 200 || status >= 300) {
                        String errBody = resp.body() != null ? resp.body().replaceAll("\\s+", " ") : "";
                        if (errBody.length() > 200) errBody = errBody.substring(0, 200) + "...";
                        logger.warning("[Yuna Grounding] model=" + model + " status=" + status + " time=" + ms + "ms body=" + errBody);
                        throw new RuntimeException("Grounding HTTP " + status);
                    }
                    logger.info("[Yuna Grounding] model=" + model + " status=" + status + " time=" + ms + "ms");
                    return formatGroundedReply(resp.body());
                });
    }

    private static String formatGroundedReply(String json) {
        Matcher tm = TEXT_PATTERN.matcher(json);
        String answer = tm.find() ? unescape(tm.group(1)).trim() : "";
        if (answer.isEmpty()) {
            throw new RuntimeException("Empty grounding response");
        }
        if (answer.length() > 600) {
            answer = answer.substring(0, 597) + "...";
        }

        StringBuilder out = new StringBuilder(answer);

        // Sources (groundingChunks)
        List<String> sources = new ArrayList<>();
        Matcher cm = CHUNK_PATTERN.matcher(json);
        while (cm.find() && sources.size() < 3) {
            String uri = cm.group(1);
            String title = unescape(cm.group(2));
            if (uri.startsWith("https://")) {
                sources.add("[" + (title.isBlank() ? "Source" : title) + "](" + uri + ")");
            }
        }
        if (!sources.isEmpty()) {
            out.append("\n**Sources:** ").append(String.join(" • ", sources));
        }

        // Google Search Suggestions (webSearchQueries)
        Matcher qm = QUERIES_PATTERN.matcher(json);
        if (qm.find()) {
            List<String> suggestions = new ArrayList<>();
            Matcher sm = QUOTED_STR.matcher(qm.group(1));
            while (sm.find() && suggestions.size() < 2) {
                String q = unescape(sm.group(1));
                String encoded = URLEncoder.encode(q, StandardCharsets.UTF_8);
                suggestions.add("[" + q + "](https://www.google.com/search?q=" + encoded + ")");
            }
            if (!suggestions.isEmpty()) {
                out.append("\n**Google Search:** ").append(String.join(" • ", suggestions));
            }
        }
        return out.toString();
    }

    private static String unescape(String s) {
        return s.replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static String jsonEscape(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "") + "\"";
    }
}
