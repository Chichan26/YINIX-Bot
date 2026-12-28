package net.yinix.network.core;

import org.bukkit.Bukkit;
import org.geysermc.floodgate.api.FloodgateApi;

import java.util.UUID;

/**
 * Resolves Java vs Bedrock (Floodgate) player identity without requiring Floodgate at runtime.
 */
public final class IdentityResolver {
    public enum AccountType {
        JAVA,
        BEDROCK
    }

    private final boolean floodgatePresent;

    public IdentityResolver() {
        this.floodgatePresent = Bukkit.getPluginManager().getPlugin("floodgate") != null;
    }

    public AccountType resolveType(UUID uuid) {
        if (floodgatePresent && FloodgateApi.getInstance().isFloodgatePlayer(uuid)) {
            return AccountType.BEDROCK;
        }
        // Floodgate Bedrock UUIDs use the 00000000-0000-0000-0009-... prefix
        if (uuid.getMostSignificantBits() == 0L && (uuid.getLeastSignificantBits() >>> 48) == 0x0009L) {
            return AccountType.BEDROCK;
        }
        return AccountType.JAVA;
    }
}
