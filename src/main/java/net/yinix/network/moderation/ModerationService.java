package net.yinix.network.moderation;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.papermc.paper.ban.BanListType;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.yinix.network.api.MuteService;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.AuditService;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.discord.DiscordService;
import net.yinix.network.messages.MessageCatalog;
import net.yinix.network.storage.DatabaseManager;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.awt.Color;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 6: Warnings (configurable expiry), Mutes (restart-persistent), and Ban Review (Discord + GUI).
 */
public final class ModerationService extends ListenerAdapter implements MuteService, Listener, CommandExecutor, TabCompleter {
    private static final Set<String> PM_CMDS = Set.of(
            "/msg", "/tell", "/w", "/r", "/reply", "/whisper", "/me", "/say", "/tm", "/teammsg",
            "/minecraft:msg", "/minecraft:tell", "/minecraft:w", "/minecraft:me", "/minecraft:say",
            "/emsg", "/etell", "/ewhisper", "/er", "/ereply"
    );
    private static final Pattern DURATION_PATTERN = Pattern.compile("^(\\d+)([smhd])$", Pattern.CASE_INSENSITIVE);

    private final ConfigManager config;
    private final DatabaseManager db;
    private final SchedulerUtil scheduler;
    private final DiscordService discord;
    private final AuditService audit;
    private final ChatFilter filter;
    private final MessageCatalog messages;

    private final Map<UUID, MuteRecord> activeMutes = new ConcurrentHashMap<>();
    private final Cache<UUID, Object> warningLocks = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(30))
            .maximumSize(5000)
            .build();
    private final Cache<String, PendingClear> pendingClears = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(35))
            .maximumSize(500)
            .build();
    private final Cache<String, Boolean> pendingApprovals = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(5))
            .maximumSize(500)
            .build();

    private record PendingClear(String staffId, UUID target, long expiresAt) {}
    private record PendingReviewRow(long id, String uuid, String playerName, String evidence) {}

    public ModerationService(ConfigManager config, DatabaseManager db, SchedulerUtil scheduler,
                             DiscordService discord, AuditService audit, ChatFilter filter, MessageCatalog messages) {
        this.config = config;
        this.db = db;
        this.scheduler = scheduler;
        this.discord = discord;
        this.audit = audit;
        this.filter = filter;
        this.messages = messages;
        loadActiveMutes();
    }

    public void registerDiscord(JDA jda) {
        if (jda != null) {
            jda.addEventListener(this);
        }
    }

    private void loadActiveMutes() {
        long now = Instant.now().toEpochMilli();
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT * FROM mutes WHERE active = TRUE");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                UUID uuid = UUID.fromString(rs.getString("mc_uuid"));
                long exp = rs.getLong("expires_at");
                Instant expInst = rs.wasNull() ? null : Instant.ofEpochMilli(exp);
                MuteRecord rec = new MuteRecord(uuid, rs.getString("reason"), rs.getString("issued_by"),
                        Instant.ofEpochMilli(rs.getLong("created_at")), expInst);
                if (!rec.isExpired(Instant.ofEpochMilli(now))) {
                    activeMutes.put(uuid, rec);
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public boolean isMuted(UUID mcUuid) {
        MuteRecord rec = activeMutes.get(mcUuid);
        if (rec == null) return false;
        if (rec.isExpired(Instant.now())) {
            activeMutes.remove(mcUuid);
            return false;
        }
        return true;
    }

    @Override
    public Optional<MuteRecord> getActiveMute(UUID mcUuid) {
        return isMuted(mcUuid) ? Optional.ofNullable(activeMutes.get(mcUuid)) : Optional.empty();
    }

    @Override
    public void applyMute(UUID mcUuid, String reason, String issuedBy, Instant expiresAt) {
        applyMute(mcUuid, reason, issuedBy, expiresAt, "manual");
    }

    private void applyMute(UUID mcUuid, String reason, String issuedBy, Instant expiresAt, String source) {
        MuteRecord rec = new MuteRecord(mcUuid, reason, issuedBy, Instant.now(), expiresAt);
        activeMutes.put(mcUuid, rec);
        scheduler.runAsync(() -> {
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "REPLACE INTO mutes (mc_uuid, reason, issued_by, created_at, expires_at, active, source) VALUES (?, ?, ?, ?, ?, TRUE, ?)")) {
                ps.setString(1, mcUuid.toString());
                ps.setString(2, reason);
                ps.setString(3, issuedBy);
                ps.setLong(4, rec.createdAt().toEpochMilli());
                if (expiresAt != null) ps.setLong(5, expiresAt.toEpochMilli());
                else ps.setNull(5, java.sql.Types.BIGINT);
                ps.setString(6, source);
                ps.executeUpdate();
            } catch (Exception e) {
                Bukkit.getLogger().log(Level.WARNING, "Failed to persist mute record", e);
            }
        });
    }

    @Override
    public void unmute(UUID mcUuid, String actor) {
        activeMutes.remove(mcUuid);
        scheduler.runAsync(() -> {
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement("UPDATE mutes SET active = FALSE WHERE mc_uuid = ?")) {
                ps.setString(1, mcUuid.toString());
                ps.executeUpdate();
            } catch (Exception e) {
                Bukkit.getLogger().log(Level.WARNING, "Failed to persist unmute record", e);
            }
        });
        audit.logAsync(actor, actor, "GAME", "UNMUTE", mcUuid.toString(), "");
    }

    public void issueWarning(UUID uuid, String playerName, String category, String reason,
                             String evidence, String issuedBy, boolean applyChatMute) {
        long now = Instant.now().toEpochMilli();
        long expires = Instant.now().plusSeconds(config.getWarningExpiryDays() * 86400L).toEpochMilli();
        int threshold = config.getBanReviewThreshold();
        scheduler.runAsync(() -> {
            int activeCount = 1;
            long warnId;
            Object lock = warningLocks.get(uuid, ignored -> new Object());
            try {
                synchronized (lock) {
                    try (Connection conn = db.getConnection()) {
                        try (PreparedStatement ins = conn.prepareStatement(
                                "INSERT INTO warnings (mc_uuid, category, reason, evidence, issued_by, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                                Statement.RETURN_GENERATED_KEYS)) {
                            ins.setString(1, uuid.toString());
                            ins.setString(2, category);
                            ins.setString(3, reason);
                            ins.setString(4, evidence);
                            ins.setString(5, issuedBy);
                            ins.setLong(6, now);
                            ins.setLong(7, expires);
                            ins.executeUpdate();
                            try (ResultSet keys = ins.getGeneratedKeys()) {
                                if (!keys.next()) throw new java.sql.SQLException("Warning insert returned no generated id");
                                warnId = keys.getLong(1);
                            }
                        }
                        try (PreparedStatement cnt = conn.prepareStatement(
                                "SELECT COUNT(*) FROM warnings WHERE mc_uuid = ? AND expires_at > ? AND revoked_at IS NULL")) {
                            cnt.setString(1, uuid.toString());
                            cnt.setLong(2, now);
                            try (ResultSet rs = cnt.executeQuery()) {
                                if (rs.next()) activeCount = rs.getInt(1);
                            }
                        }

                        if (applyChatMute && activeCount < threshold) {
                            applyMute(uuid, reason, issuedBy, Instant.now().plusSeconds(config.getMuteDurationSeconds(activeCount)), "ladder");
                        }

                        if (activeCount >= threshold && !hasExistingPendingReview(conn, uuid)) {
                            createBanReview(conn, uuid, playerName != null ? playerName : uuid.toString(), warnId, evidence);
                        }
                    }
                    deliverWarning(uuid, reason, evidence, activeCount, threshold, expires, applyChatMute);
                }
            } catch (Exception failure) {
                Bukkit.getLogger().log(Level.WARNING, "Could not save moderation warning; evidence and player identifiers omitted (category=" + category + ").", failure.getClass().getSimpleName());
                alertWarningSaveFailure();
                Player online = Bukkit.getPlayer(uuid);
                if (online != null) scheduler.runEntity(online, () -> online.sendMessage(messages.minecraft("moderation.save-failed-player", Map.of())), null);
            }
        });
    }

    private boolean hasExistingPendingReview(Connection conn, UUID uuid) throws Exception {
        try (PreparedStatement q = conn.prepareStatement("SELECT 1 FROM ban_reviews WHERE mc_uuid = ? AND status = 'PENDING' LIMIT 1")) {
            q.setString(1, uuid.toString());
            try (ResultSet rs = q.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void deliverWarning(UUID uuid, String reason, String evidence, int count, int threshold, long expires, boolean applyChatMute) {
        Player player = Bukkit.getPlayer(uuid);
        if (player == null) return;
        long duration = applyChatMute && count < threshold ? config.getMuteDurationSeconds(count) : 0;
        Instant end = duration > 0 ? Instant.now().plusSeconds(duration) : null;
        String next = count >= threshold
                ? "If an admin approves, a ban will be applied."
                : (count + 1 >= threshold ? "admin ban review" : formatDuration(config.getMuteDurationSeconds(count + 1)) + " mute");
        String durText = duration == 0 ? "No chat mute" : formatDuration(duration);
        ZoneId warningZone = config.getWarningTimeZone();
        Component rendered = messages.minecraft("moderation.warning", Map.of(
                "count", Integer.toString(count), "reason", reason, "rule", messages.rawMinecraft("moderation.rule"),
                "evidence", evidence == null ? "" : evidence, "duration", durText,
                "end_time", end == null ? "Not applicable (no mute)" : formatWarningTime(end, warningZone), "next", next,
                "expiry", formatWarningTime(Instant.ofEpochMilli(expires), warningZone)));
        if (count >= threshold) rendered = rendered.append(Component.newline()).append(messages.minecraft("moderation.ban-review-player", Map.of()));
        Component finalRendered = rendered;
        scheduler.runEntity(player, () -> player.sendMessage(finalRendered), null);
    }

    private static String formatDuration(long seconds) {
        if (seconds % 86400 == 0) return (seconds / 86400) + " day(s)";
        if (seconds % 3600 == 0) return (seconds / 3600) + " hour(s)";
        if (seconds % 60 == 0) return (seconds / 60) + " minute(s)";
        return seconds + " second(s)";
    }

    public static Optional<Long> parseDurationSeconds(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        if ("perm".equalsIgnoreCase(raw) || "permanent".equalsIgnoreCase(raw)) return Optional.of(-1L);
        Matcher m = DURATION_PATTERN.matcher(raw.trim());
        if (!m.matches()) return Optional.empty();
        long amount = Long.parseLong(m.group(1));
        if (amount <= 0) return Optional.empty();
        return switch (m.group(2).toLowerCase()) {
            case "s" -> Optional.of(amount);
            case "m" -> Optional.of(amount * 60L);
            case "h" -> Optional.of(amount * 3600L);
            case "d" -> Optional.of(amount * 86400L);
            default -> Optional.empty();
        };
    }

    public static String formatWarningTime(Instant instant, ZoneId zone) {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (VV)").withZone(zone).format(instant);
    }

    private void alertWarningSaveFailure() {
        JDA jda = discord.getJda();
        String channelId = config.getChannelId("admin-log");
        if (jda == null || channelId == null || channelId.isBlank()) return;
        TextChannel channel = jda.getTextChannelById(channelId);
        if (channel != null) channel.sendMessage(messages.discord("moderation.save-failed", Map.of("category", "moderation"))).queue(null, e -> {});
    }

    private void createBanReview(Connection conn, UUID uuid, String playerName, long warnId, String evidence) throws Exception {
        long reviewId = -1;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ban_reviews (mc_uuid, trigger_warning_id, evidence_json, status) VALUES (?, ?, ?, 'PENDING')",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, uuid.toString());
            ps.setLong(2, warnId);
            ps.setString(3, evidence != null ? evidence : "");
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) reviewId = rs.getLong(1);
            }
        }
        JDA jda = discord.getJda();
        String chId = config.getChannelId("ban-review");
        if (jda != null && chId != null && !chId.isBlank() && reviewId > 0) {
            TextChannel ch = jda.getTextChannelById(chId);
            if (ch != null) {
                long rid = reviewId;
                EmbedBuilder eb = new EmbedBuilder()
                        .setTitle(messages.discord("moderation.review-title", Map.of("id", Long.toString(rid), "player", playerName)))
                        .setColor(new Color(config.getColor("discord.cross-chat.colors.staff", 0xB388FF)))
                        .setDescription(messages.discord("moderation.review-body", Map.of("uuid", uuid.toString(), "evidence", evidence == null ? "" : evidence)))
                        .setTimestamp(Instant.now());
                ch.sendMessageEmbeds(eb.build())
                        .addActionRow(
                                Button.danger("banreview:approve:" + rid, messages.discord("moderation.button-approve", Map.of())),
                                Button.secondary("banreview:reject:" + rid, messages.discord("moderation.button-reject", Map.of()))
                        ).queue(msg -> scheduler.runAsync(() -> {
                            try (Connection c2 = db.getConnection();
                                 PreparedStatement u = c2.prepareStatement("UPDATE ban_reviews SET discord_message_id = ? WHERE id = ?")) {
                                u.setString(1, msg.getId());
                                u.setLong(2, rid);
                                u.executeUpdate();
                            } catch (Exception ignored) {}
                        }));
            }
        }
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        String id = event.getComponentId();
        if (!id.startsWith("banreview:")) return;
        if (event.getMember() == null || !event.getMember().hasPermission(Permission.ADMINISTRATOR)) {
            event.reply(messages.discord("moderation.only-admins", Map.of())).setEphemeral(true).queue();
            return;
        }
        String[] parts = id.split(":");
        boolean approve = "approve".equals(parts[1]);
        long reviewId = Long.parseLong(parts[2]);

        if (approve) {
            try (Connection c = db.getConnection();
                 PreparedStatement p = c.prepareStatement("SELECT mc_uuid FROM ban_reviews WHERE id=? AND status='PENDING'")) {
                p.setLong(1, reviewId);
                try (ResultSet r = p.executeQuery()) {
                    if (r.next()) {
                        int count = activeWarningCount(UUID.fromString(r.getString(1)));
                        if (count < config.getBanReviewThreshold()) {
                            String approvalKey = reviewId + ":" + event.getUser().getId();
                            if (pendingApprovals.asMap().remove(approvalKey) == null) {
                                pendingApprovals.put(approvalKey, Boolean.TRUE);
                                event.reply(messages.discord("moderation.review-below-threshold-confirm",
                                        Map.of("count", Integer.toString(count)))).setEphemeral(true).queue();
                                return;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        boolean resolved = resolveBanReview(reviewId, approve, event.getUser().getName(), "DISCORD");
        if (resolved) {
            event.editComponents().queue();
            event.getHook().sendMessage(messages.discord("moderation.review-decided",
                    Map.of("id", Long.toString(reviewId), "result", approve ? "APPROVED" : "REJECTED", "actor", event.getUser().getName()))).queue();
        } else {
            event.reply(messages.discord("moderation.review-already-decided", Map.of())).setEphemeral(true).queue();
        }
    }

    public boolean resolveBanReview(long reviewId, boolean approve, String actor, String source) {
        try (Connection conn = db.getConnection()) {
            String targetUuid = null;
            try (PreparedStatement q = conn.prepareStatement("SELECT mc_uuid FROM ban_reviews WHERE id = ? AND status = 'PENDING'")) {
                q.setLong(1, reviewId);
                try (ResultSet rs = q.executeQuery()) {
                    if (rs.next()) targetUuid = rs.getString("mc_uuid");
                }
            }
            if (targetUuid == null) return false;

            try (PreparedStatement u = conn.prepareStatement(
                    "UPDATE ban_reviews SET status = ?, decided_by = ?, decided_source = ?, decided_at = ?, ban_applied = ? WHERE id = ? AND status = 'PENDING'")) {
                u.setString(1, approve ? "APPROVED" : "REJECTED");
                u.setString(2, actor);
                u.setString(3, source);
                u.setLong(4, Instant.now().toEpochMilli());
                u.setBoolean(5, approve);
                u.setLong(6, reviewId);
                if (u.executeUpdate() == 0) return false;
            }
            if (approve) {
                UUID uuid = UUID.fromString(targetUuid);
                OfflinePlayer op = Bukkit.getOfflinePlayer(uuid);
                String knownName = op.getName();
                scheduler.runGlobal(() -> Bukkit.getBanList(BanListType.PROFILE)
                        .addBan(Bukkit.createProfile(uuid, knownName),
                                "YINIX Ban Review #" + reviewId + " Approved", (Instant) null, actor));
                Player online = Bukkit.getPlayer(uuid);
                if (online != null) {
                    scheduler.runEntity(online, () -> online.kick(messages.minecraft("moderation.ban-kick", Map.of("id", Long.toString(reviewId)))), null);
                }
            }
            audit.logAsync(actor, actor, source, approve ? "BAN_REVIEW_APPROVE" : "BAN_REVIEW_REJECT", targetUuid, "reviewId=" + reviewId);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player p = event.getPlayer();
        if (isMuted(p.getUniqueId())) {
            event.setCancelled(true);
            p.sendMessage(messages.minecraft("moderation.muted", Map.of()));
            return;
        }
        String plain = PlainTextComponentSerializer.plainText().serialize(event.message());
        var res = filter.evaluate(plain);
        if (res.flagged()) {
            event.setCancelled(true);
            p.sendMessage(messages.minecraft("moderation.chat-blocked", Map.of()));
            issueWarning(p.getUniqueId(), p.getName(), "CHAT", "Filtered chat", plain, "SYSTEM", true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent event) {
        String msg = event.getMessage();
        String lower = msg.toLowerCase().split(" ")[0];
        if (!PM_CMDS.contains(lower)) return;
        Player p = event.getPlayer();
        if (isMuted(p.getUniqueId())) {
            event.setCancelled(true);
            p.sendMessage(messages.minecraft("moderation.pm-muted", Map.of()));
            return;
        }
        var res = filter.evaluate(msg);
        if (res.flagged()) {
            event.setCancelled(true);
            p.sendMessage(messages.minecraft("moderation.pm-blocked", Map.of()));
            issueWarning(p.getUniqueId(), p.getName(), "CHAT", "Filtered PM", msg, "SYSTEM", true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onSign(SignChangeEvent event) {
        String joined = String.join(" ", event.lines().stream()
                .map(c -> PlainTextComponentSerializer.plainText().serialize(c)).toList());
        if (filter.evaluate(joined).flagged()) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(messages.minecraft("moderation.sign-blocked", Map.of()));
            issueWarning(event.getPlayer().getUniqueId(), event.getPlayer().getName(), "CHAT", "Filtered sign", joined, "SYSTEM", true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBook(PlayerEditBookEvent event) {
        String joined = String.join(" ", event.getNewBookMeta().pages().stream()
                .map(c -> PlainTextComponentSerializer.plainText().serialize(c)).toList());
        if (filter.evaluate(joined).flagged()) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(messages.minecraft("moderation.book-blocked", Map.of()));
            issueWarning(event.getPlayer().getUniqueId(), event.getPlayer().getName(), "CHAT", "Filtered book", joined, "SYSTEM", true);
        }
    }

    @EventHandler
    public void onAnvil(PrepareAnvilEvent event) {
        ItemStack res = event.getResult();
        if (res == null || !res.hasItemMeta()) return;
        ItemMeta meta = res.getItemMeta();
        if (meta.hasDisplayName()) {
            String name = PlainTextComponentSerializer.plainText().serialize(meta.displayName());
            if (filter.evaluate(name).flagged()) {
                event.setResult(null);
            }
        }
    }

    @EventHandler
    public void onGuiClick(InventoryClickEvent event) {
        String title = PlainTextComponentSerializer.plainText().serialize(event.getView().title());
        String configuredTitle = PlainTextComponentSerializer.plainText().serialize(messages.minecraftBody("moderation.gui-title", Map.of()));
        if (!title.equals(configuredTitle)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player admin) || !admin.hasPermission("yinix.banreview")) return;
        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || !clicked.hasItemMeta()) return;
        String name = PlainTextComponentSerializer.plainText().serialize(clicked.getItemMeta().displayName());
        Matcher reviewNumber = Pattern.compile("(\\d+)").matcher(name);
        if (reviewNumber.find()) {
            long id = Long.parseLong(reviewNumber.group(1));
            boolean approve = !event.isRightClick();
            scheduler.runAsync(() -> {
                boolean ok = resolveBanReview(id, approve, admin.getName(), "GAME");
                scheduler.runEntity(admin, () -> {
                    admin.closeInventory();
                    admin.sendMessage(messages.minecraft(
                            ok ? (approve ? "moderation.review-approved" : "moderation.review-rejected") : "moderation.review-already-decided",
                            Map.of("id", Long.toString(id))));
                }, null);
            });
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String cmd = command.getName().toLowerCase();
        if ("banreview".equals(cmd)) {
            if (!(sender instanceof Player admin) || !admin.hasPermission("yinix.banreview")) {
                sender.sendMessage(messages.minecraft("moderation.no-permission", Map.of()));
                return true;
            }
            scheduler.runAsync(() -> {
                List<PendingReviewRow> rows = new ArrayList<>();
                try (Connection conn = db.getConnection();
                     PreparedStatement ps = conn.prepareStatement("SELECT id, mc_uuid, evidence_json FROM ban_reviews WHERE status = 'PENDING' ORDER BY id LIMIT 27");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long id = rs.getLong("id");
                        String uuidStr = rs.getString("mc_uuid");
                        String evidence = rs.getString("evidence_json");
                        String labelName = uuidStr.length() >= 8 ? uuidStr.substring(0, 8) : uuidStr;
                        try {
                            OfflinePlayer op = Bukkit.getOfflinePlayer(UUID.fromString(uuidStr));
                            if (op.getName() != null && !op.getName().isBlank()) labelName = op.getName();
                        } catch (IllegalArgumentException ignored) {}
                        rows.add(new PendingReviewRow(id, uuidStr, labelName, evidence == null ? "" : evidence));
                    }
                } catch (Exception ignored) {}
                scheduler.runEntity(admin, () -> {
                    if (!admin.isOnline()) return;
                    Inventory gui = Bukkit.createInventory(null, 27, messages.minecraftBody("moderation.gui-title", Map.of()));
                    int slot = 0;
                    for (PendingReviewRow row : rows) {
                        ItemStack item = new ItemStack(Material.PAPER);
                        ItemMeta m = item.getItemMeta();
                        m.displayName(messages.minecraftBody("moderation.gui-item",
                                Map.of("id", Long.toString(row.id()), "uuid", row.playerName())));
                        List<Component> lore = new ArrayList<>();
                        if (!row.evidence().isBlank()) {
                            String ev = row.evidence().length() > 60 ? row.evidence().substring(0, 57) + "..." : row.evidence();
                            lore.add(messages.minecraftBody("moderation.gui-evidence", Map.of("evidence", ev)));
                        }
                        lore.add(messages.minecraftBody("moderation.gui-approve", Map.of()));
                        lore.add(messages.minecraftBody("moderation.gui-reject", Map.of()));
                        m.lore(lore);
                        item.setItemMeta(m);
                        gui.setItem(slot++, item);
                    }
                    admin.openInventory(gui);
                }, null);
            });
            return true;
        }
        if ("mute".equals(cmd)) {
            if (!sender.hasPermission("yinix.mute")) {
                sender.sendMessage(messages.minecraft("moderation.no-permission", Map.of()));
                return true;
            }
            if (args.length < 1) {
                sender.sendMessage(messages.minecraft("moderation.mute-usage", Map.of()));
                return true;
            }
            OfflinePlayer t = resolveCachedPlayer(args[0]);
            if (t == null) {
                sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of()));
                return true;
            }
            long durationSeconds = 3600L;
            String durationLabel = "1h";
            int reasonStart = 1;
            if (args.length >= 2) {
                Optional<Long> parsed = parseDurationSeconds(args[1]);
                if (parsed.isPresent()) {
                    durationSeconds = parsed.get();
                    durationLabel = durationSeconds < 0 ? "permanent" : args[1].toLowerCase();
                    reasonStart = 2;
                }
            }
            String reason = args.length > reasonStart
                    ? String.join(" ", Arrays.copyOfRange(args, reasonStart, args.length))
                    : "Muted by staff";
            Instant expiresAt = durationSeconds < 0 ? null : Instant.now().plusSeconds(durationSeconds);
            applyMute(t.getUniqueId(), reason, sender.getName(), expiresAt);
            audit.logAsync(actorId(sender), sender.getName(), "GAME", "MUTE", t.getUniqueId().toString(), "duration=" + durationLabel + ", reason=" + reason);
            sender.sendMessage(messages.minecraft("moderation.mute-success",
                    Map.of("player", t.getName() != null ? t.getName() : args[0], "duration", durationLabel)));
            return true;
        }
        if ("unmute".equals(cmd)) {
            if (!sender.hasPermission("yinix.mute")) {
                sender.sendMessage(messages.minecraft("moderation.no-permission", Map.of()));
                return true;
            }
            if (args.length < 1) {
                sender.sendMessage(messages.minecraft("moderation.unmute-usage", Map.of()));
                return true;
            }
            OfflinePlayer t = resolveCachedPlayer(args[0]);
            if (t == null) {
                sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of()));
                return true;
            }
            unmute(t.getUniqueId(), sender.getName());
            sender.sendMessage(messages.minecraft("moderation.unmute-success", Map.of("player", t.getName() != null ? t.getName() : args[0])));
            return true;
        }
        if ("warn".equals(cmd)) {
            if (!sender.hasPermission("yinix.warn.manage") && !("view".equalsIgnoreCase(args.length > 0 ? args[0] : "") && sender instanceof Player)) {
                sender.sendMessage(messages.minecraft("moderation.warn-permission", Map.of()));
                return true;
            }
            if (args.length == 0) {
                sender.sendMessage(messages.minecraft("moderation.warn-usage", Map.of()));
                return true;
            }
            if ("view".equalsIgnoreCase(args[0])) {
                if (args.length > 2) { sender.sendMessage(messages.minecraft("moderation.warn-view-usage", Map.of())); return true; }
                if (args.length == 1 && sender instanceof Player self) { viewWarnings(sender, self.getUniqueId(), false); return true; }
                if (args.length == 1) { sender.sendMessage(messages.minecraft("moderation.warn-view-usage", Map.of())); return true; }
                if (!sender.hasPermission("yinix.warn.manage")) { sender.sendMessage(messages.minecraft("moderation.warn-permission", Map.of())); return true; }
                OfflinePlayer target = resolveCachedPlayer(args[1]);
                if (target == null) { sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of())); return true; }
                viewWarnings(sender, target.getUniqueId(), true);
                return true;
            }
            if ("add".equalsIgnoreCase(args[0])) {
                if (args.length < 3) { sender.sendMessage(messages.minecraft("moderation.warn-add-usage", Map.of())); return true; }
                OfflinePlayer t = resolveCachedPlayer(args[1]);
                if (t == null) { sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of())); return true; }
                if (sender instanceof Player staff) {
                    if (t.getUniqueId().equals(staff.getUniqueId())) { sender.sendMessage(messages.minecraft("moderation.warn-self", Map.of())); return true; }
                    if (hasHigherWarningAuthority(staff, t)) { sender.sendMessage(messages.minecraft("moderation.warn-exempt", Map.of())); return true; }
                }
                String reason = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
                issueWarning(t.getUniqueId(), t.getName(), "MANUAL", reason, reason, sender.getName(), config.manualWarningAppliesLadderMute());
                audit.logAsync(actorId(sender), sender.getName(), "GAME", "MANUAL_WARNING", t.getUniqueId().toString(), "category=MANUAL");
                sender.sendMessage(messages.minecraft("moderation.warning-issued", Map.of("player", t.getName() != null ? t.getName() : args[1])));
                return true;
            }
            if ("remove".equalsIgnoreCase(args[0])) {
                if (!sender.hasPermission("yinix.warn.remove")) { sender.sendMessage(messages.minecraft("moderation.warn-remove-permission", Map.of())); return true; }
                if (args.length < 3) { sender.sendMessage(messages.minecraft("moderation.warn-remove-usage", Map.of())); return true; }
                OfflinePlayer target = resolveCachedPlayer(args[1]);
                if (target == null) { sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of())); return true; }
                if (sender instanceof Player staff && target.getUniqueId().equals(staff.getUniqueId()) && !staff.hasPermission("yinix.warn.remove.self")) {
                    sender.sendMessage(messages.minecraft("moderation.warn-self-remove", Map.of()));
                    return true;
                }
                revokeWarning(sender, target.getUniqueId(), args[2], args.length > 3 ? String.join(" ", Arrays.copyOfRange(args, 3, args.length)) : "");
                return true;
            }
            if ("clear".equalsIgnoreCase(args[0])) {
                if (!sender.hasPermission("yinix.warn.clear")) { sender.sendMessage(messages.minecraft("moderation.warn-clear-permission", Map.of())); return true; }
                if (args.length < 2 || args.length > 3) { sender.sendMessage(messages.minecraft("moderation.warn-clear-usage", Map.of())); return true; }
                OfflinePlayer target = resolveCachedPlayer(args[1]);
                if (target == null) { sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of())); return true; }
                if (sender instanceof Player staff && target.getUniqueId().equals(staff.getUniqueId()) && !staff.hasPermission("yinix.warn.remove.self")) {
                    sender.sendMessage(messages.minecraft("moderation.warn-self-remove", Map.of()));
                    return true;
                }
                String staffKey = actorId(sender);
                String token = staffKey + ":" + target.getUniqueId();
                String targetName = target.getName() != null ? target.getName() : args[1];
                if (args.length < 3 || !"confirm".equalsIgnoreCase(args[2])) {
                    scheduler.runAsync(() -> {
                        int count = activeWarningCount(target.getUniqueId());
                        pendingClears.put(token, new PendingClear(staffKey, target.getUniqueId(), System.currentTimeMillis() + 30_000));
                        sendToSender(sender, messages.minecraft("moderation.warn-confirm",
                                Map.of("count", Integer.toString(count), "player", targetName)));
                    });
                    return true;
                }
                PendingClear pending = pendingClears.asMap().remove(token);
                if (pending == null || pending.expiresAt() < System.currentTimeMillis()) {
                    sender.sendMessage(messages.minecraft("moderation.warn-confirm", Map.of("count", "0", "player", targetName)));
                    return true;
                }
                clearWarnings(sender, target.getUniqueId(), targetName);
                return true;
            }
            sender.sendMessage(messages.minecraft("moderation.warn-usage", Map.of()));
            return true;
        }
        sender.sendMessage(messages.minecraft("common.usage-error", Map.of()));
        return true;
    }

    private String actorId(CommandSender sender) {
        return sender instanceof Player p ? p.getUniqueId().toString() : "CONSOLE";
    }

    private void sendToSender(CommandSender sender, Component message) {
        if (sender instanceof Player p) scheduler.runEntity(p, () -> p.sendMessage(message), null);
        else scheduler.runGlobal(() -> sender.sendMessage(message));
    }

    private OfflinePlayer resolveCachedPlayer(String input) {
        String normalized = input.startsWith(".") ? input.substring(1) : input;
        Player online = Bukkit.getPlayerExact(input);
        if (online == null) online = Bukkit.getPlayerExact(normalized);
        if (online != null) return online;
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(input);
        if (cached == null && !normalized.equals(input)) cached = Bukkit.getOfflinePlayerIfCached(normalized);
        return cached;
    }

    private int activeWarningCount(UUID uuid) {
        try (Connection c = db.getConnection();
             PreparedStatement p = c.prepareStatement("SELECT COUNT(*) FROM warnings WHERE mc_uuid=? AND revoked_at IS NULL AND expires_at > ?")) {
            p.setString(1, uuid.toString());
            p.setLong(2, Instant.now().toEpochMilli());
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getInt(1) : 0;
            }
        } catch (Exception ignored) {
            return 0;
        }
    }

    private void revokeWarning(CommandSender sender, UUID target, String idText, String reason) {
        scheduler.runAsync(() -> {
            long id;
            try {
                id = Long.parseLong(idText);
            } catch (NumberFormatException badId) {
                sendToSender(sender, messages.minecraft("moderation.warn-id-not-found", Map.of()));
                return;
            }
            try (Connection c = db.getConnection()) {
                c.setAutoCommit(false);
                try (PreparedStatement p = c.prepareStatement("SELECT mc_uuid, revoked_at FROM warnings WHERE id=?")) {
                    p.setLong(1, id);
                    try (ResultSet r = p.executeQuery()) {
                        if (!r.next() || !target.toString().equals(r.getString(1))) {
                            c.rollback();
                            sendToSender(sender, messages.minecraft("moderation.warn-id-not-found", Map.of()));
                            return;
                        }
                        if (r.getObject(2) != null) {
                            c.rollback();
                            sendToSender(sender, messages.minecraft("moderation.warn-already-revoked", Map.of("id", idText)));
                            return;
                        }
                    }
                }
                try (PreparedStatement p = c.prepareStatement("UPDATE warnings SET revoked_by=?, revoked_at=?, revoke_reason=? WHERE id=? AND revoked_at IS NULL")) {
                    p.setString(1, sender.getName());
                    p.setLong(2, Instant.now().toEpochMilli());
                    p.setString(3, reason);
                    p.setLong(4, id);
                    p.executeUpdate();
                }
                int count = countInTransaction(c, target);
                c.commit();
                audit.logAsync(actorId(sender), sender.getName(), "GAME", "WARNING_REVOKE", target.toString(), "warning_id=" + id);
                sendToSender(sender, messages.minecraft("moderation.warn-revoked", Map.of("id", idText)));
                notifyReviewIfBelow(sender, target, count);
            } catch (Exception e) {
                sendToSender(sender, messages.minecraft("common.generic-error", Map.of()));
            }
        });
    }

    private void clearWarnings(CommandSender sender, UUID target, String name) {
        scheduler.runAsync(() -> {
            try (Connection c = db.getConnection()) {
                c.setAutoCommit(false);
                int count;
                int unmutedRows;
                try (PreparedStatement p = c.prepareStatement("UPDATE warnings SET revoked_by=?, revoked_at=?, revoke_reason=? WHERE mc_uuid=? AND revoked_at IS NULL AND expires_at > ?")) {
                    p.setString(1, sender.getName());
                    p.setLong(2, Instant.now().toEpochMilli());
                    p.setString(3, "Cleared by staff");
                    p.setString(4, target.toString());
                    p.setLong(5, Instant.now().toEpochMilli());
                    count = p.executeUpdate();
                }
                try (PreparedStatement p = c.prepareStatement("UPDATE mutes SET active=FALSE WHERE mc_uuid=? AND active=TRUE AND source='ladder'")) {
                    p.setString(1, target.toString());
                    unmutedRows = p.executeUpdate();
                }
                c.commit();
                if (unmutedRows > 0) {
                    activeMutes.remove(target);
                }
                int remaining = activeWarningCount(target);
                audit.logAsync(actorId(sender), sender.getName(), "GAME", "WARNING_CLEAR", target.toString(), "count=" + count);
                sendToSender(sender, messages.minecraft("moderation.warn-clear-result",
                        Map.of("count", Integer.toString(count), "player", name, "mute", unmutedRows > 0 ? "yes" : "no")));
                notifyReviewIfBelow(sender, target, remaining);
            } catch (Exception e) {
                sendToSender(sender, messages.minecraft("common.generic-error", Map.of()));
            }
        });
    }

    private int countInTransaction(Connection c, UUID target) throws Exception {
        try (PreparedStatement p = c.prepareStatement("SELECT COUNT(*) FROM warnings WHERE mc_uuid=? AND revoked_at IS NULL AND expires_at > ?")) {
            p.setString(1, target.toString());
            p.setLong(2, Instant.now().toEpochMilli());
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getInt(1) : 0;
            }
        }
    }

    private void notifyReviewIfBelow(CommandSender sender, UUID target, int count) {
        if (count >= config.getBanReviewThreshold()) return;
        scheduler.runAsync(() -> {
            try (Connection c = db.getConnection();
                 PreparedStatement p = c.prepareStatement("SELECT id FROM ban_reviews WHERE mc_uuid=? AND status='PENDING' LIMIT 1")) {
                p.setString(1, target.toString());
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) return;
                    long id = r.getLong(1);
                    sendToSender(sender, messages.minecraft("moderation.warn-review-note",
                            Map.of("id", Long.toString(id), "count", Integer.toString(count))));
                    JDA jda = discord.getJda();
                    String channelId = config.getChannelId("admin-log");
                    TextChannel channel = (jda == null || channelId == null || channelId.isBlank()) ? null : jda.getTextChannelById(channelId);
                    if (channel != null) {
                        channel.sendMessage(messages.discord("moderation.review-count-dropped",
                                Map.of("id", Long.toString(id), "count", Integer.toString(count), "actor", sender.getName()))).queue();
                    }
                }
            } catch (Exception ignored) {}
        });
    }

    private boolean hasHigherWarningAuthority(Player staff, OfflinePlayer target) {
        if (target.isOnline() && target.getPlayer().hasPermission("yinix.warn.exempt")) return true;
        try {
            Class<?> provider = Class.forName("net.luckperms.api.LuckPermsProvider");
            Object lp = provider.getMethod("get").invoke(null);
            Object users = lp.getClass().getMethod("getUserManager").invoke(lp);
            Object staffUser = users.getClass().getMethod("getUser", UUID.class).invoke(users, staff.getUniqueId());
            Object targetUser = users.getClass().getMethod("getUser", UUID.class).invoke(users, target.getUniqueId());
            if (staffUser == null || targetUser == null) return false;
            Object staffMeta = staffUser.getClass().getMethod("getCachedData").invoke(staffUser);
            staffMeta = staffMeta.getClass().getMethod("getMetaData").invoke(staffMeta);
            Object targetMeta = targetUser.getClass().getMethod("getCachedData").invoke(targetUser);
            targetMeta = targetMeta.getClass().getMethod("getMetaData").invoke(targetMeta);
            Integer staffWeight = (Integer) staffMeta.getClass().getMethod("getWeight").invoke(staffMeta);
            Integer targetWeight = (Integer) targetMeta.getClass().getMethod("getWeight").invoke(targetMeta);
            return targetWeight != null && targetWeight > (staffWeight == null ? 0 : staffWeight);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    private void viewWarnings(CommandSender sender, UUID uuid, boolean staff) {
        scheduler.runAsync(() -> {
            String sql = staff
                    ? "SELECT id, reason, created_at, expires_at, revoked_at, revoked_by, revoke_reason FROM warnings WHERE mc_uuid = ? ORDER BY id"
                    : "SELECT id, reason, created_at, expires_at, revoked_at, revoked_by, revoke_reason FROM warnings WHERE mc_uuid = ? AND revoked_at IS NULL AND expires_at > ? ORDER BY id";
            ZoneId zone = config.getWarningTimeZone();
            try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                if (!staff) ps.setLong(2, Instant.now().toEpochMilli());
                try (ResultSet rs = ps.executeQuery()) {
                    List<Component> lines = new ArrayList<>();
                    while (rs.next()) {
                        if (rs.getObject(5) != null && staff) {
                            lines.add(messages.minecraft("moderation.warn-view-revoked", Map.of(
                                    "id", Long.toString(rs.getLong(1)),
                                    "reason", rs.getString(2),
                                    "revoker", rs.getString(6),
                                    "revoked_at", formatWarningTime(Instant.ofEpochMilli(rs.getLong(5)), zone),
                                    "revoke_reason", rs.getString(7) == null ? "" : rs.getString(7))));
                        } else {
                            lines.add(messages.minecraft("moderation.warn-view-line", Map.of(
                                    "id", Long.toString(rs.getLong(1)),
                                    "reason", staff ? rs.getString(2) : "Warning issued",
                                    "created", formatWarningTime(Instant.ofEpochMilli(rs.getLong(3)), zone),
                                    "expiry", formatWarningTime(Instant.ofEpochMilli(rs.getLong(4)), zone))));
                        }
                    }
                    if (lines.isEmpty()) lines.add(messages.minecraft("moderation.warn-view-none", Map.of()));
                    if (sender instanceof Player p) scheduler.runEntity(p, () -> lines.forEach(p::sendMessage), null);
                    else scheduler.runGlobal(() -> lines.forEach(sender::sendMessage));
                }
            } catch (Exception ignored) {
                sendToSender(sender, messages.minecraft("common.generic-error", Map.of()));
            }
        });
    }

    @EventHandler
    public void onWarningJoin(PlayerJoinEvent event) {
        scheduler.runAsync(() -> {
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT reason, created_at, expires_at FROM warnings WHERE mc_uuid = ? AND revoked_at IS NULL AND expires_at > ? ORDER BY id DESC LIMIT 1")) {
                ps.setString(1, event.getPlayer().getUniqueId().toString());
                ps.setLong(2, Instant.now().toEpochMilli());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return;
                    int count;
                    try (PreparedStatement cp = conn.prepareStatement("SELECT COUNT(*) FROM warnings WHERE mc_uuid = ? AND revoked_at IS NULL AND expires_at > ?")) {
                        cp.setString(1, event.getPlayer().getUniqueId().toString());
                        cp.setLong(2, Instant.now().toEpochMilli());
                        try (ResultSet cr = cp.executeQuery()) {
                            cr.next();
                            count = cr.getInt(1);
                        }
                    }
                    Component notice = messages.minecraft("moderation.warn-offline-notice",
                            Map.of("reason", rs.getString(1), "count", Integer.toString(count)));
                    scheduler.runEntity(event.getPlayer(), () -> event.getPlayer().sendMessage(notice), null);
                }
            } catch (Exception ignored) {}
        });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String cmd = command.getName().toLowerCase();
        if ("mute".equals(cmd) || "unmute".equals(cmd)) {
            if (args.length == 1) {
                return Bukkit.getOnlinePlayers().stream().map(Player::getName)
                        .filter(n -> n.toLowerCase().startsWith(args[0].toLowerCase())).toList();
            }
            if ("mute".equals(cmd) && args.length == 2) {
                return List.of("10m", "1h", "24h", "7d", "perm").stream()
                        .filter(s -> s.startsWith(args[1].toLowerCase())).toList();
            }
            return List.of();
        }
        if (!"warn".equals(cmd)) return List.of();
        if (args.length == 1) {
            List<String> subs = new ArrayList<>();
            subs.add("view");
            if (sender.hasPermission("yinix.warn.manage")) subs.add("add");
            if (sender.hasPermission("yinix.warn.remove")) subs.add("remove");
            if (sender.hasPermission("yinix.warn.clear")) subs.add("clear");
            return subs.stream().filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        }
        if (args.length == 2 && Set.of("add", "view", "remove", "clear").contains(args[0].toLowerCase())) {
            return Bukkit.getOnlinePlayers().stream().map(Player::getName)
                    .filter(n -> n.toLowerCase().startsWith(args[1].toLowerCase())).toList();
        }
        if (args.length == 3 && "clear".equalsIgnoreCase(args[0])) {
            return List.of("confirm").stream().filter(s -> s.startsWith(args[2].toLowerCase())).toList();
        }
        return List.of();
    }
}
