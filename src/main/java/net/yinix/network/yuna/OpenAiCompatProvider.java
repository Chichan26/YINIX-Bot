package net.yinix.network.yuna;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.yinix.network.api.AiProvider;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * OpenAI-compatible REST adapter with Gson serialization/parsing, non-blocking retry-once on 429/timeout,
 * and safe diagnostics.
 */
public final class OpenAiCompatProvider implements AiProvider {
    private final String providerName;
    private final String endpointUrl;
    private final String apiKey;
    private final String model;
    private final HttpClient http;
    private final Logger logger;

    public OpenAiCompatProvider(String providerName, String endpointUrl, String apiKey, String model,
                                HttpClient http, Logger logger) {
        this.providerName = providerName;
        this.endpointUrl = endpointUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.http = http;
        this.logger = logger;
    }

    @Override
    public String name() {
        return providerName;
    }

    @Override
    public CompletableFuture<String> complete(String systemPrompt, List<Message> history, String userPrompt) {
        return complete(systemPrompt, history, userPrompt, 220);
    }

    @Override
    public CompletableFuture<String> complete(String systemPrompt, List<Message> history, String userPrompt, int maxTokens) {
        if (apiKey == null || apiKey.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Missing AI API key"));
        }
        JsonArray messages = new JsonArray();
        messages.add(roleMessage("system", systemPrompt));
        for (Message m : history) {
            messages.add(roleMessage(m.role(), m.content()));
        }
        messages.add(roleMessage("user", userPrompt));

        JsonObject payload = new JsonObject();
        payload.addProperty("model", model);
        payload.addProperty("max_tokens", Math.max(40, maxTokens));
        payload.addProperty("temperature", 0.3);
        payload.add("messages", messages);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(endpointUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();

        return sendWithRetry(req, true);
    }

    private static JsonObject roleMessage(String role, String content) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", role);
        msg.addProperty("content", content == null ? "" : content);
        return msg;
    }

    private CompletableFuture<String> sendWithRetry(HttpRequest req, boolean allowRetry) {
        long startNs = System.nanoTime();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .handle((resp, err) -> {
                    long ms = (System.nanoTime() - startNs) / 1_000_000L;
                    if (err != null) {
                        Throwable cause = err.getCause() != null ? err.getCause() : err;
                        logger.warning("[Yuna AI] model=" + model + " error=" + cause.getClass().getSimpleName() + " time=" + ms + "ms");
                        if (allowRetry && cause instanceof HttpTimeoutException) {
                            return CompletableFuture.supplyAsync(() -> null,
                                    CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS))
                                    .thenCompose(v -> sendWithRetry(req, false));
                        }
                        return CompletableFuture.<String>failedFuture(cause);
                    }

                    int status = resp.statusCode();
                    String remReq = resp.headers().firstValue("x-ratelimit-remaining-requests").orElse("-");
                    String remTok = resp.headers().firstValue("x-ratelimit-remaining-tokens").orElse("-");
                    String retryAfter = resp.headers().firstValue("retry-after").orElse("-");

                    if (status >= 200 && status < 300) {
                        ParsedCompletion parsed = parseCompletion(resp.body());
                        logger.info("[Yuna AI] model=" + model + " status=" + status + " time=" + ms + "ms usage=" + parsed.usage()
                                + " finish=" + parsed.finishReason() + " remReq=" + remReq + " remTok=" + remTok);
                        if (parsed.content() == null || parsed.content().isBlank()) {
                            logger.warning("[Yuna AI] blank content: status=" + status + " finish=" + parsed.finishReason()
                                    + " body_head=" + head(resp.body(), 300));
                        }
                        return CompletableFuture.completedFuture(parsed.content());
                    }

                    String errBody = head(resp.body(), 200);
                    logger.warning("[Yuna AI] model=" + model + " status=" + status + " time=" + ms + "ms retryAfter="
                            + retryAfter + " remReq=" + remReq + " remTok=" + remTok + " body=" + errBody);

                    if (status == 429 && allowRetry) {
                        long waitSec = parseRetryAfter(retryAfter);
                        if (waitSec > 5) {
                            return CompletableFuture.<String>failedFuture(new BusyException("Yuna is busy (retry-after " + waitSec + "s)"));
                        }
                        return CompletableFuture.supplyAsync(() -> null,
                                CompletableFuture.delayedExecutor(Math.max(1, waitSec), TimeUnit.SECONDS))
                                .thenCompose(v -> sendWithRetry(req, false));
                    }
                    return CompletableFuture.<String>failedFuture(new RuntimeException("AI HTTP " + status));
                })
                .thenCompose(f -> f);
    }

    public static final class BusyException extends RuntimeException {
        public BusyException(String msg) { super(msg); }
    }

    public record ParsedCompletion(String content, String finishReason, String usage) {}

    public static ParsedCompletion parseCompletion(String json) {
        if (json == null || json.isBlank()) return new ParsedCompletion(null, "missing", "-");
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            String usage = root.has("usage") && root.get("usage").isJsonObject()
                    ? root.get("usage").toString() : "-";
            if (!root.has("choices") || !root.get("choices").isJsonArray()) {
                return new ParsedCompletion(null, "missing", usage);
            }
            JsonArray choices = root.getAsJsonArray("choices");
            if (choices.isEmpty() || !choices.get(0).isJsonObject()) {
                return new ParsedCompletion(null, "empty", usage);
            }
            JsonObject first = choices.get(0).getAsJsonObject();
            String finish = first.has("finish_reason") && !first.get("finish_reason").isJsonNull()
                    ? first.get("finish_reason").getAsString() : "missing";
            if (!first.has("message") || !first.get("message").isJsonObject()) {
                return new ParsedCompletion(null, finish, usage);
            }
            JsonObject msg = first.getAsJsonObject("message");
            JsonElement contentEl = msg.get("content");
            if (contentEl == null || contentEl.isJsonNull()) {
                return new ParsedCompletion(null, finish, usage);
            }
            if (contentEl.isJsonPrimitive()) {
                return new ParsedCompletion(contentEl.getAsString().trim(), finish, usage);
            }
            if (contentEl.isJsonArray()) {
                StringBuilder out = new StringBuilder();
                for (JsonElement part : contentEl.getAsJsonArray()) {
                    if (part.isJsonObject() && part.getAsJsonObject().has("text")) {
                        out.append(part.getAsJsonObject().get("text").getAsString());
                    }
                }
                return new ParsedCompletion(out.toString().trim(), finish, usage);
            }
            return new ParsedCompletion(null, finish, usage);
        } catch (Exception e) {
            return new ParsedCompletion(null, "parse_error", "-");
        }
    }

    private static long parseRetryAfter(String raw) {
        try { return Long.parseLong(raw.trim()); } catch (Exception e) { return 1L; }
    }

    private static String head(String text, int limit) {
        if (text == null) return "missing";
        String value = text.replaceAll("\\s+", " ");
        return value.length() > limit ? value.substring(0, limit) + "..." : value;
    }
}
