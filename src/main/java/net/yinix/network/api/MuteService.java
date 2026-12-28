package net.yinix.network.api;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Authoritative mute lookup & management contract implemented in Step 6.
 */
public interface MuteService {
    record MuteRecord(UUID mcUuid, String reason, String issuedBy, Instant createdAt, Instant expiresAt) {
        public boolean isExpired(Instant now) {
            return expiresAt != null && !now.isBefore(expiresAt);
        }
    }

    boolean isMuted(UUID mcUuid);

    Optional<MuteRecord> getActiveMute(UUID mcUuid);

    void applyMute(UUID mcUuid, String reason, String issuedBy, Instant expiresAt);

    void unmute(UUID mcUuid, String actor);
}
