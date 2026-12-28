package net.yinix.network.api;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Swappable AI provider contract for Yuna (Step 5).
 */
public interface AiProvider {
    record Message(String role, String content) {}

    String name();

    CompletableFuture<String> complete(String systemPrompt, List<Message> history, String userPrompt);

    default CompletableFuture<String> complete(String systemPrompt, List<Message> history, String userPrompt, int maxTokens) {
        return complete(systemPrompt, history, userPrompt);
    }
}
