package net.yinix.network.yuna;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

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

/**
 * Native Gemini API client with Grounding with Google Search (tools: [{google_search: {}}]).
 */
public final class GeminiGroundingProvider {
    private final String apiKey;
    private final String model;
    private final HttpClient http;
    private final Logger logger;

    public GeminiGroundingProvider(String apiKey, String model, HttpClient http, Logger logger) {
        this.apiKey = apiKey;
        this.model = model;
        this.http = http;
        this.logger = logger;
    }

    public CompletableFuture<String> searchAndAnswer(String systemPrompt, String userPrompt) {
        if (apiKey == null || apiKey.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Missing AI API key"));
        }
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";

        JsonObject sysPart = new JsonObject();
        sysPart.addProperty("text", systemPrompt);
        JsonArray sysParts = new JsonArray();
        sysParts.add(sysPart);
        JsonObject sysInstruction = new JsonObject();
        sysInstruction.add("parts", sysParts);

        JsonObject userPart = new JsonObject();
        userPart.addProperty("text", userPrompt);
        JsonArray userParts = new JsonArray();
        userParts.add(userPart);
        JsonObject userContent = new JsonObject();
        userContent.addProperty("role", "user");
        userContent.add("parts", userParts);
        JsonArray contents = new JsonArray();
        contents.add(userContent);

        JsonObject googleSearchTool = new JsonObject();
        googleSearchTool.add("google_search", new JsonObject());
        JsonArray tools = new JsonArray();
        tools.add(googleSearchTool);

        JsonObject payload = new JsonObject();
        payload.add("systemInstruction", sysInstruction);
        payload.add("contents", contents);
        payload.add("tools", tools);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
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

    public static String formatGroundedReply(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonArray candidates = root.getAsJsonArray("candidates");
        if (candidates == null || candidates.isEmpty()) {
            throw new RuntimeException("Empty grounding response");
        }
        JsonObject first = candidates.get(0).getAsJsonObject();
        StringBuilder answerBuilder = new StringBuilder();
        if (first.has("content") && first.get("content").isJsonObject()) {
            JsonArray parts = first.getAsJsonObject("content").getAsJsonArray("parts");
            if (parts != null) {
                for (JsonElement el : parts) {
                    if (el.isJsonObject() && el.getAsJsonObject().has("text")) {
                        answerBuilder.append(el.getAsJsonObject().get("text").getAsString());
                    }
                }
            }
        }
        String answer = answerBuilder.toString().trim();
        if (answer.isEmpty()) {
            throw new RuntimeException("Empty grounding response");
        }
        if (answer.length() > 600) {
            answer = answer.substring(0, 597) + "...";
        }

        StringBuilder out = new StringBuilder(answer);
        if (first.has("groundingMetadata") && first.get("groundingMetadata").isJsonObject()) {
            JsonObject meta = first.getAsJsonObject("groundingMetadata");
            List<String> sources = new ArrayList<>();
            if (meta.has("groundingChunks") && meta.get("groundingChunks").isJsonArray()) {
                for (JsonElement chunkEl : meta.getAsJsonArray("groundingChunks")) {
                    if (sources.size() >= 3 || !chunkEl.isJsonObject()) break;
                    JsonObject chunk = chunkEl.getAsJsonObject();
                    if (!chunk.has("web") || !chunk.get("web").isJsonObject()) continue;
                    JsonObject web = chunk.getAsJsonObject("web");
                    String uri = web.has("uri") ? web.get("uri").getAsString() : "";
                    String title = web.has("title") ? web.get("title").getAsString() : "";
                    if (uri.startsWith("https://")) {
                        sources.add("[" + (title.isBlank() ? "Source" : title) + "](" + uri + ")");
                    }
                }
            }
            if (!sources.isEmpty()) {
                out.append("\n**Sources:** ").append(String.join(" • ", sources));
            }

            List<String> suggestions = new ArrayList<>();
            if (meta.has("webSearchQueries") && meta.get("webSearchQueries").isJsonArray()) {
                for (JsonElement qEl : meta.getAsJsonArray("webSearchQueries")) {
                    if (suggestions.size() >= 2 || !qEl.isJsonPrimitive()) break;
                    String q = qEl.getAsString();
                    String encoded = URLEncoder.encode(q, StandardCharsets.UTF_8);
                    suggestions.add("[" + q + "](https://www.google.com/search?q=" + encoded + ")");
                }
            }
            if (!suggestions.isEmpty()) {
                out.append("\n**Google Search:** ").append(String.join(" • ", suggestions));
            }
        }
        return out.toString();
    }
}
