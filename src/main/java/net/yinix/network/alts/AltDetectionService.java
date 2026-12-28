package net.yinix.network.alts;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.kyori.adventure.text.Component;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.AuditService;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.discord.DiscordService;
import net.yinix.network.messages.MessageCatalog;
import net.yinix.network.storage.DatabaseManager;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.plugin.Plugin;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.awt.Color;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Step 4: Alt Account Detection using keyed HMAC-SHA256 IP hashes (secret outside DB).
 */
public final class AltDetectionService implements Listener, CommandExecutor, TabCompleter {
    private final ConfigManager config;
    private final DatabaseManager db;
    private final DiscordService discord;
    private final AuditService audit;
    private final SchedulerUtil scheduler;
    private final Logger logger;
    private final MessageCatalog messages;
    private final Cache<UUID, Long> lastAlertSent = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(24))
            .maximumSize(5000)
            .build();

    public AltDetectionService(Plugin plugin, ConfigManager config, DatabaseManager db, DiscordService discord,
                               AuditService audit, SchedulerUtil scheduler, Logger logger, MessageCatalog messages) {
        this.config = config;
        this.db = db;
        this.discord = discord;
        this.audit = audit;
        this.scheduler = scheduler;
        this.logger = logger;
        this.messages = messages;

        Bukkit.getAsyncScheduler().runAtFixedRate(plugin, task -> purgeExpired(), 1, 24, TimeUnit.HOURS);
    }

    @EventHandler
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        String key = config.getIpHmacKey();
        if (key == null || key.isBlank()) return;

        InetAddress addr = event.getAddress();
        if (addr == null || addr.isLoopbackAddress()) return;

        String hmac = computeHmac(key, addr.getHostAddress());
        UUID uuid = event.getUniqueId();
        long now = Instant.now().toEpochMilli();

        try (Connection conn = db.getConnection()) {
            String upsertSql = "mariadb".equals(db.getDialect())
                    ? "INSERT INTO ip_hashes (mc_uuid, ip_hmac, first_seen, last_seen) VALUES (?, ?, ?, ?) "
                      + "ON DUPLICATE KEY UPDATE last_seen = VALUES(last_seen)"
                    : "INSERT INTO ip_hashes (mc_uuid, ip_hmac, first_seen, last_seen) VALUES (?, ?, ?, ?) "
                      + "ON CONFLICT(mc_uuid, ip_hmac) DO UPDATE SET last_seen = excluded.last_seen";
            try (PreparedStatement up = conn.prepareStatement(upsertSql)) {
                up.setString(1, uuid.toString());
                up.setString(2, hmac);
                up.setLong(3, now);
                up.setLong(4, now);
                up.executeUpdate();
            }

            List<String> matches = new ArrayList<>();
            try (PreparedStatement q = conn.prepareStatement(
                    "SELECT mc_uuid FROM ip_hashes WHERE ip_hmac = ? AND mc_uuid <> ?")) {
                q.setString(1, hmac);
                q.setString(2, uuid.toString());
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) {
                        String other = rs.getString("mc_uuid");
                        if (!isAllowlisted(conn, uuid.toString(), other)) {
                            matches.add(formatUuid(other));
                        }
                    }
                }
            }

            if (!matches.isEmpty()) {
                long cooldownMs = Math.max(0L, config.getLong("alts.alert-cooldown-seconds", 3600)) * 1000L;
                Long lastAlert = lastAlertSent.getIfPresent(uuid);
                if (cooldownMs == 0 || lastAlert == null || now - lastAlert >= cooldownMs) {
                    lastAlertSent.put(uuid, now);
                    alertAdmins(event.getName(), uuid, matches);
                }
            }
        } catch (Exception e) {
            logger.warning("Alt detection check failed: " + e.getMessage());
        }
    }

    private boolean isAllowlisted(Connection conn, String a, String b) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM alt_allowlist WHERE (uuid_a = ? AND uuid_b = ?) OR (uuid_a = ? AND uuid_b = ?) LIMIT 1")) {
            ps.setString(1, a);
            ps.setString(2, b);
            ps.setString(3, b);
            ps.setString(4, a);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void alertAdmins(String name, UUID uuid, List<String> otherAccounts) {
        JDA jda = discord.getJda();
        String chId = config.getChannelId("alt-alerts");
        if (jda == null || chId == null || chId.isBlank()) return;
        TextChannel ch = jda.getTextChannelById(chId);
        if (ch == null) return;
        EmbedBuilder eb = new EmbedBuilder()
                .setTitle(messages.discord("alts.embed-title", Map.of()))
                .setColor(Color.ORANGE)
                .setDescription(messages.discord("alts.embed-body", Map.of(
                        "player", name,
                        "uuid", uuid.toString(),
                        "matches", String.join("\n• ", otherAccounts))))
                .setFooter(messages.discord("alts.embed-footer", Map.of()))
                .setTimestamp(Instant.now());
        ch.sendMessageEmbeds(eb.build()).queue(null, err -> {});
    }

    public void purgeExpired() {
        long retentionDays = Math.max(1L, config.getLong("alts.retention-days", 90));
        long cutoff = Instant.now().minusSeconds(retentionDays * 86400L).toEpochMilli();
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM ip_hashes WHERE last_seen < ?")) {
            ps.setLong(1, cutoff);
            ps.executeUpdate();
        } catch (Exception ignored) {
        }
    }

    public static String computeHmac(String secret, String ip) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(ip.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("yinix.alts")) {
            sender.sendMessage(messages.minecraft("alts.no-permission", Map.of()));
            return true;
        }
        if (args.length >= 2 && "check".equalsIgnoreCase(args[0])) {
            OfflinePlayer target = resolveCachedPlayer(args[1]);
            if (target == null) {
                sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of()));
                return true;
            }
            UUID targetUuid = target.getUniqueId();
            String targetName = target.getName() != null ? target.getName() : args[1];
            scheduler.runAsync(() -> {
                List<String> matches = new ArrayList<>();
                try (Connection conn = db.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "SELECT DISTINCT h2.mc_uuid FROM ip_hashes h1 JOIN ip_hashes h2 ON h1.ip_hmac = h2.ip_hmac WHERE h1.mc_uuid = ? AND h2.mc_uuid <> ?")) {
                    ps.setString(1, targetUuid.toString());
                    ps.setString(2, targetUuid.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String other = rs.getString(1);
                            String tag = isAllowlisted(conn, targetUuid.toString(), other) ? " (allowlisted)" : "";
                            matches.add(formatUuid(other) + tag);
                        }
                    }
                } catch (Exception e) {
                    sendToSender(sender, messages.minecraft("alts.database-error", Map.of()));
                    return;
                }
                if (matches.isEmpty()) {
                    sendToSender(sender, messages.minecraft("alts.check-none", Map.of("player", targetName)));
                } else {
                    sendToSender(sender, messages.minecraft("alts.check-found",
                            Map.of("player", targetName, "matches", String.join(", ", matches))));
                }
            });
            return true;
        }
        if (args.length >= 3 && "allow".equalsIgnoreCase(args[0])) {
            OfflinePlayer p1 = resolveCachedPlayer(args[1]);
            OfflinePlayer p2 = resolveCachedPlayer(args[2]);
            if (p1 == null || p2 == null) {
                sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of()));
                return true;
            }
            String note = args.length > 3 ? String.join(" ", Arrays.copyOfRange(args, 3, args.length)) : "Household";
            String name1 = p1.getName() != null ? p1.getName() : args[1];
            String name2 = p2.getName() != null ? p2.getName() : args[2];
            scheduler.runAsync(() -> {
                try (Connection conn = db.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "INSERT INTO alt_allowlist (uuid_a, uuid_b, note, added_by, created_at) VALUES (?, ?, ?, ?, ?)")) {
                    ps.setString(1, p1.getUniqueId().toString());
                    ps.setString(2, p2.getUniqueId().toString());
                    ps.setString(3, note);
                    ps.setString(4, sender.getName());
                    ps.setLong(5, Instant.now().toEpochMilli());
                    ps.executeUpdate();
                    audit.logAsync(sender.getName(), sender.getName(), "GAME", "ALT_ALLOWLIST_ADD",
                            p1.getUniqueId() + "," + p2.getUniqueId(), note);
                    sendToSender(sender, messages.minecraft("alts.allow-success", Map.of("player1", name1, "player2", name2)));
                } catch (Exception e) {
                    sendToSender(sender, messages.minecraft("alts.database-error", Map.of()));
                }
            });
            return true;
        }
        if (args.length >= 3 && "remove".equalsIgnoreCase(args[0])) {
            OfflinePlayer p1 = resolveCachedPlayer(args[1]);
            OfflinePlayer p2 = resolveCachedPlayer(args[2]);
            if (p1 == null || p2 == null) {
                sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of()));
                return true;
            }
            String name1 = p1.getName() != null ? p1.getName() : args[1];
            String name2 = p2.getName() != null ? p2.getName() : args[2];
            scheduler.runAsync(() -> {
                try (Connection conn = db.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "DELETE FROM alt_allowlist WHERE (uuid_a = ? AND uuid_b = ?) OR (uuid_a = ? AND uuid_b = ?)")) {
                    ps.setString(1, p1.getUniqueId().toString());
                    ps.setString(2, p2.getUniqueId().toString());
                    ps.setString(3, p2.getUniqueId().toString());
                    ps.setString(4, p1.getUniqueId().toString());
                    ps.executeUpdate();
                    audit.logAsync(sender.getName(), sender.getName(), "GAME", "ALT_ALLOWLIST_REMOVE",
                            p1.getUniqueId() + "," + p2.getUniqueId(), "");
                    sendToSender(sender, messages.minecraft("alts.remove-success", Map.of("player1", name1, "player2", name2)));
                } catch (Exception e) {
                    sendToSender(sender, messages.minecraft("alts.database-error", Map.of()));
                }
            });
            return true;
        }
        sender.sendMessage(messages.minecraft("commands.alts.usage", Map.of()));
        return true;
    }

    private void sendToSender(CommandSender sender, Component message) {
        if (sender instanceof Player p) scheduler.runEntity(p, () -> p.sendMessage(message), null);
        else scheduler.runGlobal(() -> sender.sendMessage(message));
    }

    private OfflinePlayer resolveCachedPlayer(String input) {
        Player online = Bukkit.getPlayerExact(input);
        if (online != null) return online;
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(input);
        if (cached != null) return cached;
        if (input.startsWith(".")) {
            online = Bukkit.getPlayerExact(input.substring(1));
            if (online != null) return online;
            return Bukkit.getOfflinePlayerIfCached(input.substring(1));
        }
        return null;
    }

    private String formatUuid(String uuidStr) {
        try {
            OfflinePlayer op = Bukkit.getOfflinePlayer(UUID.fromString(uuidStr));
            if (op.getName() != null && !op.getName().isBlank()) {
                return op.getName() + " (`" + uuidStr + "`)";
            }
        } catch (IllegalArgumentException ignored) {}
        return uuidStr;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("yinix.alts")) return List.of();
        if (args.length == 1) {
            return List.of("check", "allow", "remove").stream()
                    .filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        }
        if (args.length == 2 || (args.length == 3 && ("allow".equalsIgnoreCase(args[0]) || "remove".equalsIgnoreCase(args[0])))) {
            return Bukkit.getOnlinePlayers().stream().map(Player::getName)
                    .filter(n -> n.toLowerCase().startsWith(args[args.length - 1].toLowerCase())).toList();
        }
        return List.of();
    }
}
