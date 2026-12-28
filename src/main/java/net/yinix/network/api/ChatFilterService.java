package net.yinix.network.api;

/**
 * Chat & text filter contract implemented in Step 6 and shared with Cross-Chat and Yuna.
 */
public interface ChatFilterService {
    record FilterResult(boolean flagged, String matchedTerm, String sanitizedText) {}

    FilterResult evaluate(String input);
}
