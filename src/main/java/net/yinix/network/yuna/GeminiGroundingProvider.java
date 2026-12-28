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
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Native Gemini API client with Grounding with Google Search (tools: [{google_search: {}}]),
 * non-blocking 429/timeout retry-once, and domain filtering on returned sources.
 */
public final class GeminiGroundingProvider {
    private final String apiKey;
    private final String model;
    private final List<String> includeDomains;
    private final List<String> excludeDomains;
    private final HttpClient http;
    private final Logger logger;

    public GeminiGroundingProvider(String apiKey, String model, HttpClient http, Logger logger) {
        this(apiKey, model, List.of(), List.of(), http, logger);
    }

    public GeminiGroundingProvider(String apiKey, String model, List<String> includeDomains,
                                   List<String> excludeDomains, HttpClient http, Logger logger) {
        this.apiKey = apiKey;
        this.model = model;
        this.includeDomains = normalizeDomains(includeDomains);
        this.excludeDomains = normalizeDomains(excludeDomains);
        this.http = http;
        this.logger = logger;
    }

    public CompletableFuture<String> searchAndAnswer(String systemPrompt, String userPrompt) {
        if (apiKey == null || apiKey.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Missing AI API key"));
        }
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent";

        StringBuilder effectiveSystem = new StringBuilder(systemPrompt == null ? "" : systemPrompt);
        if (!includeDomains.isEmpty()) {
            effectiveSystem.append("\nPrefer official sources from: ").append(String.join(", ", includeDomains)).append('.');
        }
        if (!excludeDomains.isEmpty()) {
            effectiveSystem.append("\nAvoid citing sources from: ").append(String.join(", ", excludeDomains)).append('.');
        }

        JsonObject sysPart = new JsonObject();
        sysPart.addProperty("text", effectiveSystem.toString());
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

        return sendWithRetry(req, true);
    }

    private CompletableFuture<String> sendWithRetry(HttpRequest req, boolean allowRetry) {
        long startNs = System.nanoTime();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .handle((resp, err) -> {
                    long ms = (System.nanoTime() - startNs) / 1_000_000L;
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        logger.warning("[Yuna Grounding] model=" + model + " error=" + cause.getClass().getSimpleName() + " time=" + ms + "ms");
                        if (allowRetry && cause instanceof HttpTimeoutException) {
                            return CompletableFuture.supplyAsync(() -> null,
                                    CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS))
                                    .thenCompose(v -> sendWithRetry(req, false));
                        }
                        return CompletableFuture.<String>failedFuture(cause);
                    }

                    int status = resp.statusCode();
                    if (status >= 200 && status < 300) {
                        logger.info("[Yuna Grounding] model=" + model + " status=" + status + " time=" + ms + "ms");
                        try {
                            return CompletableFuture.completedFuture(formatGroundedReply(resp.body(), includeDomains, excludeDomains));
                        } catch (Exception parseErr) {
                            return CompletableFuture.<String>failedFuture(parseErr);
                        }
                    }

                    String retryAfter = resp.headers().firstValue("retry-after").orElse("-");
                    String errBody = resp.body() != null ? resp.body().replaceAll("\\s+", " ") : "";
                    if (errBody.length() > 200) errBody = errBody.substring(0, 200) + "...";
                    logger.warning("[Yuna Grounding] model=" + model + " status=" + status + " time=" + ms + "ms retryAfter="
                            + retryAfter + " body=" + errBody);

                    if (status == 429 && allowRetry) {
                        long waitSec = parseRetryAfter(retryAfter);
                        if (waitSec > 5) {
                            return CompletableFuture.<String>failedFuture(new OpenAiCompatProvider.BusyException("Yuna grounding busy"));
                        }
                        return CompletableFuture.supplyAsync(() -> null,
                                CompletableFuture.delayedExecutor(Math.max(1, waitSec), TimeUnit.SECONDS))
                                .thenCompose(v -> sendWithRetry(req, false));
                    }
                    return CompletableFuture.<String>failedFuture(new RuntimeException("Grounding HTTP " + status));
                })
                .thenCompose(f -> f);
    }

    public static String formatGroundedReply(String json) {
        return formatGroundedReply(json, List.of(), List.of());
    }

    public static String formatGroundedReply(String json, List<String> includeDomains, List<String> excludeDomains) {
        List<String> inc = normalizeDomains(includeDomains);
        List<String> exc = normalizeDomains(excludeDomains);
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
        if (answer.length() > 800) {
            answer = answer.substring(0, 797) + "...";
        }

        StringBuilder out = new StringBuilder(answer);
        if (first.has("groundingMetadata") && first.get("groundingMetadata").isJsonObject()) {
            JsonObject meta = first.getAsJsonObject("groundingMetadata");
            List<String> preferredSources = new ArrayList<>();
            List<String> fallbackSources = new ArrayList<>();
            if (meta.has("groundingChunks") && meta.get("groundingChunks").isJsonArray()) {
                for (JsonElement chunkEl : meta.getAsJsonArray("groundingChunks")) {
                    if (!chunkEl.isJsonObject()) continue;
                    JsonObject chunk = chunkEl.getAsJsonObject();
                    if (!chunk.has("web") || !chunk.get("web").isJsonObject()) continue;
                    JsonObject web = chunk.getAsJsonObject("web");
                    String uri = web.has("uri") ? web.get("uri").getAsString() : "";
                    String title = web.has("title") ? web.get("title").getAsString() : "";
                    if (!uri.startsWith("https://")) continue;
                    String host = extractHost(uri);
                    String titleLower = title.toLowerCase(Locale.ROOT);
                    if (matchesAnyDomain(host, titleLower, exc)) continue;
                    String formatted = "[" + (title.isBlank() ? "Source" : title) + "](" + uri + ")";
                    if (inc.isEmpty() || matchesAnyDomain(host, titleLower, inc)) {
                        if (preferredSources.size() < 3) preferredSources.add(formatted);
                    } else if (fallbackSources.size() < 3) {
                        fallbackSources.add(formatted);
                    }
                }
            }
            List<String> sources = !preferredSources.isEmpty() ? preferredSources : fallbackSources;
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

    private static List<String> normalizeDomains(List<String> domains) {
        if (domains == null || domains.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String d : domains) {
            if (d != null && !d.isBlank()) {
                out.add(d.trim().toLowerCase(Locale.ROOT));
            }
        }
        return List.copyOf(out);
    }

    private static String extractHost(String uri) {
        try {
            String host = URI.create(uri).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean matchesAnyDomain(String host, String titleLower, List<String> domains) {
        for (String d : domains) {
            if (host.equals(d) || host.endsWith("." + d) || titleLower.contains(d)) {
                return true;
            }
        }
        return false;
    }

    private static long parseRetryAfter(String raw) {
        try { return Long.parseLong(raw.trim()); } catch (Exception e) { return 1L; }
    }
}
