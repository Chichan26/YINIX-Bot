package net.yinix.network.yuna;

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
 * OpenAI-compatible REST adapter with non-blocking retry-once on 429/timeout and safe diagnostics.
 */
public final class OpenAiCompatProvider implements AiProvider {
    private final String providerName;
    private final String endpointUrl;
    private final String apiKey;
    private final String model;
    private final HttpClient http;
    private final Logger logger;

    public OpenAiCompatProvider(String providerName, String endpointUrl, String apiKey, String model, Logger logger) {
        this.providerName = providerName;
        this.endpointUrl = endpointUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.logger = logger;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    @Override
    public String name() {
        return providerName;
    }

    @Override
    public CompletableFuture<String> complete(String systemPrompt, List<Message> history, String userPrompt) {
        if (apiKey == null || apiKey.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Missing AI API key"));
        }
        StringBuilder messagesJson = new StringBuilder("[");
        messagesJson.append("{\"role\":\"system\",\"content\":").append(jsonEscape(systemPrompt)).append("}");
        for (Message m : history) {
            messagesJson.append(",{\"role\":").append(jsonEscape(m.role()))
                    .append(",\"content\":").append(jsonEscape(m.content())).append("}");
        }
        messagesJson.append(",{\"role\":\"user\",\"content\":").append(jsonEscape(userPrompt)).append("}]");

        String body = "{\"model\":" + jsonEscape(model) + ",\"max_tokens\":220,\"temperature\":0.3,\"messages\":" + messagesJson + "}";

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(endpointUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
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
                        logger.warning("[Yuna AI] model=" + model + " error=" + cause.getClass().getSimpleName() + " time=" + ms + "ms");
                        logger.warning("[Yuna debug] request failed: " + cause.getClass().getSimpleName());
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
                        String usage = extractUsage(resp.body());
                        logger.info("[Yuna AI] model=" + model + " status=" + status + " time=" + ms + "ms usage=" + usage
                                + " remReq=" + remReq + " remTok=" + remTok);
                        String extracted = extractContent(resp.body());
                        String finish = debugField(resp.body(), "finish_reason");
                        int choices = countOccurrences(resp.body(), "\"index\"");
                        boolean contentPresent = resp.body() != null && resp.body().contains("\"content\":");
                        boolean refusalPresent = resp.body() != null && resp.body().contains("\"refusal\":");
                        if (extracted == null || extracted.isBlank())
                            logger.warning("[Yuna debug] blank content: status=" + status + " finish_reason=" + finish + " choices=" + choices + " content_present=" + contentPresent + " refusal_present=" + refusalPresent + " body_head=" + head(resp.body(), 400));
                        else
                            logger.info("[Yuna debug] ok finish_reason=" + finish + " reply_chars=" + extracted.length());
                        return CompletableFuture.completedFuture(extracted);
                    }

                    String errBody = resp.body() != null ? resp.body().replaceAll("\\s+", " ") : "";
                    if (errBody.length() > 200) errBody = errBody.substring(0, 200) + "...";
                    logger.warning("[Yuna AI] model=" + model + " status=" + status + " time=" + ms + "ms retryAfter="
                            + retryAfter + " remReq=" + remReq + " remTok=" + remTok + " body=" + errBody);
                    logger.warning("[Yuna debug] http error: status=" + status + " body_head=" + head(resp.body(), 300));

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

    private static long parseRetryAfter(String raw) {
        try { return Long.parseLong(raw.trim()); } catch (Exception e) { return 1L; }
    }

    private static String extractUsage(String json) {
        int idx = json.indexOf("\"usage\":{");
        if (idx < 0) return "-";
        int end = json.indexOf("}", idx);
        return end > idx ? json.substring(idx + 8, end + 1) : "-";
    }

    private static String extractContent(String json) {
        int idx = json.indexOf("\"content\":\"");
        if (idx < 0) return "I'm not sure right now—please ask a staff member!";
        int start = idx + 11;
        StringBuilder out = new StringBuilder();
        boolean esc = false;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (esc) {
                if (c == 'n') out.append('\n');
                else if (c == '"') out.append('"');
                else if (c == '\\') out.append('\\');
                else out.append(c);
                esc = false;
            } else if (c == '\\') {
                esc = true;
            } else if (c == '"') {
                break;
            } else {
                out.append(c);
            }
        }
        return out.toString().trim();
    }

    private static String debugField(String json, String field) {
        try {
            int i=json.indexOf("\""+field+"\":"); if(i<0) return "missing";
            int start=i+field.length()+3, end=json.indexOf(',',start); if(end<0) end=json.indexOf('}',start);
            return end>start?json.substring(start,end).replace("\"","").trim():"unparsed";
        } catch (Exception e) { return "unparsed"; }
    }
    private static int countOccurrences(String text,String needle) { int count=0,at=0; while(text!=null&&(at=text.indexOf(needle,at))>=0){count++;at+=needle.length();} return count; }
    private static String head(String text,int limit) { if(text==null) return "missing"; String value=text.replaceAll("\\s+"," "); return value.length()>limit?value.substring(0,limit):value; }

    private static String jsonEscape(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "") + "\"";
    }
}
