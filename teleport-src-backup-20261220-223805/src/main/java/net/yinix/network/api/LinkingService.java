package net.yinix.network.api;

import java.util.Optional;
import java.util.UUID;

/**
 * Account linking lookup contract implemented in Step 3.
 */
public interface LinkingService {
    Optional<UUID> getMinecraftUuid(String discordId);

    Optional<String> getDiscordId(UUID mcUuid);
}
