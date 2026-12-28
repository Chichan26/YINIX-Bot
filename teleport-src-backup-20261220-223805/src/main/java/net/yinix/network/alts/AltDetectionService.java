package net.yinix.network.alts;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.AuditService;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.discord.DiscordService;
import net.yinix.network.storage.DatabaseManager;
import net.yinix.network.messages.MessageCatalog;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.awt.Color;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Step 4: Alt Account Detection using keyed HMAC-SHA256 IP hashes (secret outside DB).
 */
public final class AltDetectionService implements Listener, CommandExecutor {
    private final ConfigManager config;
    private final DatabaseManager db;
    private final DiscordService discord;
    private final AuditService audit;
    private final Logger logger;
    private final MessageCatalog messages;

    public AltDetectionService(ConfigManager config, DatabaseManager db, DiscordService discord,
                               AuditService audit, SchedulerUtil scheduler, Logger logger, MessageCatalog messages) {
        this.config = config;
        this.db = db;
        this.discord = discord;
        this.audit = audit;
        this.logger = logger;
        this.messages = messages;

        Bukkit.getAsyncScheduler().runAtFixedRate(
                Bukkit.getPluginManager().getPlugin("YINIXNetwork"),
                task -> purgeExpired(), 1, 24, TimeUnit.HOURS);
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
            try (PreparedStatement up = conn.prepareStatement(
                    "INSERT INTO ip_hashes (mc_uuid, ip_hmac, first_seen, last_seen) VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT(mc_uuid, ip_hmac) DO UPDATE SET last_seen = excluded.last_seen")) {
                up.setString(1, uuid.toString());
                up.setString(2, hmac);
                up.setLong(3, now);
                up.setLong(4, now);
                up.executeUpdate();
            } catch (Exception e) {
                // MariaDB fallback
                try (PreparedStatement up2 = conn.prepareStatement(
                        "REPLACE INTO ip_hashes (mc_uuid, ip_hmac, first_seen, last_seen) VALUES (?, ?, ?, ?)")) {
                    up2.setString(1, uuid.toString());
                    up2.setString(2, hmac);
                    up2.setLong(3, now);
                    up2.setLong(4, now);
                    up2.executeUpdate();
                }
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
                            matches.add(other);
                        }
                    }
                }
            }

            if (!matches.isEmpty()) {
                alertAdmins(event.getName(), uuid, matches);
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

    private void alertAdmins(String name, UUID uuid, List<String> otherUuids) {
        JDA jda = discord.getJda();
        String chId = config.getChannelId("alt-alerts");
        if (jda == null || chId == null || chId.isBlank()) return;
        TextChannel ch = jda.getTextChannelById(chId);
        if (ch == null) return;
        EmbedBuilder eb = new EmbedBuilder()
                .setTitle(messages.discord("alts.embed-title", Map.of()))
                .setColor(Color.ORANGE)
                .setDescription(messages.discord("alts.embed-body", Map.of("player", name, "uuid", uuid.toString(), "matches", String.join("\\n- ", otherUuids))))
                .setFooter(messages.discord("alts.embed-footer", Map.of()))
                .setTimestamp(Instant.now());
        ch.sendMessageEmbeds(eb.build()).queue();
    }

    public void purgeExpired() {
        long cutoff = Instant.now().minusSeconds(90L * 86400L).toEpochMilli();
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
        if (args.length >= 3 && "allow".equalsIgnoreCase(args[0])) {
            OfflinePlayer p1 = Bukkit.getOfflinePlayer(args[1]);
            OfflinePlayer p2 = Bukkit.getOfflinePlayer(args[2]);
            String note = args.length > 3 ? String.join(" ", java.util.Arrays.copyOfRange(args, 3, args.length)) : "Household";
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
                sender.sendMessage(messages.minecraft("alts.allow-success", Map.of("player1", args[1], "player2", args[2])));
            } catch (Exception e) {
                sender.sendMessage(messages.minecraft("alts.database-error", Map.of()));
            }
            return true;
        }
        sender.sendMessage(messages.minecraft("commands.alts.usage", Map.of()));
        return true;
    }
}
