package net.yinix.network.announcements;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.AuditService;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.messages.MessageCatalog;
import net.yinix.network.storage.DatabaseManager;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.awt.Color;
import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 1: Discord slash command (/announce) + modal + editable templates + scheduling.
 */
public final class AnnouncementService extends ListenerAdapter {
    private static final Pattern DELAY_PATTERN = Pattern.compile("^(\\d+)([smhd]?)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNOWFLAKE_PATTERN = Pattern.compile("^\\d{17,20}$");

    private final Plugin plugin;
    private final ConfigManager config;
    private final DatabaseManager db;
    private final SchedulerUtil scheduler;
    private final AuditService audit;
    private final Logger logger;
    private final MessageCatalog messages;
    private volatile YamlConfiguration templates;

    public AnnouncementService(Plugin plugin, ConfigManager config, DatabaseManager db,
                               SchedulerUtil scheduler, AuditService audit, MessageCatalog messages) {
        this.plugin = plugin;
        this.config = config;
        this.db = db;
        this.scheduler = scheduler;
        this.audit = audit;
        this.logger = plugin.getLogger();
        this.messages = messages;
        reloadTemplates();
    }

    public void reloadTemplates() {
        File file = new File(plugin.getDataFolder(), "templates/announcements.yml");
        if (!file.exists()) {
            plugin.saveResource("templates/announcements.yml", false);
        }
        this.templates = YamlConfiguration.loadConfiguration(file);
    }

    public void registerDiscord(JDA jda) {
        if (jda == null) return;
        jda.addEventListener(this);
        Bukkit.getAsyncScheduler().runAtFixedRate(plugin, task -> pollScheduled(jda),
                15, 15, TimeUnit.SECONDS);
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if (!"announce".equals(event.getName())) return;
        if (event.getMember() == null || !event.getMember().hasPermission(Permission.MANAGE_SERVER)) {
            event.reply(messages.discord("announcement.no-permission", Map.of())).setEphemeral(true).queue();
            return;
        }
        String sub = event.getSubcommandName();
        if ("list".equals(sub)) {
            handleList(event);
            return;
        }
        if ("cancel".equals(sub)) {
            handleCancel(event);
            return;
        }
        String category = event.getOption("category") != null
                ? event.getOption("category").getAsString() : "UPDATE";

        Modal modal = Modal.create("yinix:announce:" + category, messages.discord("announcement.modal-title", Map.of("category", category)))
                .addActionRow(TextInput.create("title", messages.discord("announcement.title-label", Map.of()), TextInputStyle.SHORT).setRequired(true).build())
                .addActionRow(TextInput.create("body", messages.discord("announcement.body-label", Map.of()), TextInputStyle.PARAGRAPH).setRequired(true).build())
                .addActionRow(TextInput.create("schedule", messages.discord("announcement.schedule-label", Map.of()), TextInputStyle.SHORT)
                        .setRequired(false).setValue(messages.discord("announcement.schedule-default", Map.of())).build())
                .addActionRow(TextInput.create("role", messages.discord("announcement.role-label", Map.of()), TextInputStyle.SHORT)
                        .setRequired(false).build())
                .addActionRow(TextInput.create("ingame", messages.discord("announcement.ingame-label", Map.of()), TextInputStyle.SHORT)
                        .setRequired(false).setValue(messages.discord("announcement.ingame-default", Map.of())).build())
                .build();
        event.replyModal(modal).queue();
    }

    private void handleList(SlashCommandInteractionEvent event) {
        event.deferReply(true).queue(hook -> scheduler.runAsync(() -> {
            List<String> lines = new java.util.ArrayList<>();
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT id, category, payload_json, scheduled_for FROM scheduled_announcements WHERE status = 'PENDING' ORDER BY scheduled_for LIMIT 15");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String payload = rs.getString("payload_json");
                    String title = payload != null ? payload.split("\n---\n", 2)[0] : "Announcement";
                    lines.add(messages.discord("announcement.list-item", Map.of(
                            "id", Long.toString(rs.getLong("id")),
                            "category", rs.getString("category"),
                            "title", title,
                            "timestamp", Long.toString(rs.getLong("scheduled_for") / 1000))));
                }
            } catch (Exception e) {
                logger.log(Level.WARNING, "Failed to list scheduled announcements", e);
                hook.sendMessage(messages.discord("common.generic-error", Map.of())).queue(null, err -> {});
                return;
            }
            if (lines.isEmpty()) {
                hook.sendMessage(messages.discord("announcement.list-empty", Map.of())).queue(null, err -> {});
            } else {
                hook.sendMessage(messages.discord("announcement.list-header", Map.of("text", String.join("\n", lines))))
                        .queue(null, err -> {});
            }
        }));
    }

    private void handleCancel(SlashCommandInteractionEvent event) {
        long id = event.getOption("id") != null ? event.getOption("id").getAsLong() : -1L;
        String actorId = event.getUser().getId();
        String actorName = event.getUser().getName();
        event.deferReply(true).queue(hook -> scheduler.runAsync(() -> {
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE scheduled_announcements SET status = 'CANCELLED' WHERE id = ? AND status = 'PENDING'")) {
                ps.setLong(1, id);
                int updated = ps.executeUpdate();
                if (updated > 0) {
                    audit.logAsync(actorId, actorName, "DISCORD", "ANNOUNCE_CANCEL", Long.toString(id), "");
                    hook.sendMessage(messages.discord("announcement.cancelled", Map.of("id", Long.toString(id)))).queue(null, err -> {});
                } else {
                    hook.sendMessage(messages.discord("announcement.not-found", Map.of("id", Long.toString(id)))).queue(null, err -> {});
                }
            } catch (Exception e) {
                logger.log(Level.WARNING, "Failed to cancel scheduled announcement #" + id, e);
                hook.sendMessage(messages.discord("common.generic-error", Map.of())).queue(null, err -> {});
            }
        }));
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        if (!event.getModalId().startsWith("yinix:announce:")) return;
        String category = event.getModalId().substring("yinix:announce:".length());
        String title = event.getValue("title").getAsString();
        String body = event.getValue("body").getAsString();
        String delayRaw = event.getValue("schedule") != null ? event.getValue("schedule").getAsString().trim() : "0";
        String roleId = event.getValue("role") != null ? event.getValue("role").getAsString().trim() : "";
        boolean ingame = event.getValue("ingame") != null
                && "yes".equalsIgnoreCase(event.getValue("ingame").getAsString().trim());

        Optional<Long> parsedDelay = parseDelaySeconds(delayRaw);
        if (parsedDelay.isEmpty()) {
            event.reply(messages.discord("announcement.invalid-schedule", Map.of())).setEphemeral(true).queue();
            return;
        }
        if (!roleId.isBlank() && !isAllowedRole(roleId)) {
            event.reply(messages.discord("announcement.invalid-role", Map.of())).setEphemeral(true).queue();
            return;
        }

        long delaySec = parsedDelay.get();
        long sendAt = Instant.now().plusSeconds(delaySec).toEpochMilli();
        String authorName = event.getUser().getName();

        if (delaySec <= 0) {
            publishNow(event.getJDA(), category, title, body, roleId, ingame, authorName);
            event.reply(messages.discord("announcement.published", Map.of())).setEphemeral(true).queue();
        } else {
            scheduler.runAsync(() -> {
                try (Connection conn = db.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "INSERT INTO scheduled_announcements (category, payload_json, target_discord, target_ingame, role_ping, scheduled_for, created_by, status) VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING')")) {
                    ps.setString(1, category);
                    ps.setString(2, title + "\n---\n" + body);
                    ps.setString(3, config.getChannelId("announcements"));
                    ps.setBoolean(4, ingame);
                    ps.setString(5, roleId);
                    ps.setLong(6, sendAt);
                    ps.setString(7, authorName);
                    ps.executeUpdate();
                } catch (Exception e) {
                    logger.log(Level.WARNING, "Failed to schedule announcement", e);
                }
            });
            event.reply(messages.discord("announcement.scheduled", Map.of("timestamp", Long.toString(sendAt / 1000))))
                    .setEphemeral(true).queue();
        }
        audit.logAsync(event.getUser().getId(), authorName, "DISCORD",
                "ANNOUNCE_" + category, title, "delay=" + delaySec + "s, ingame=" + ingame);
    }

    private void pollScheduled(JDA jda) {
        long now = Instant.now().toEpochMilli();
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id, category, payload_json, target_ingame, role_ping, created_by FROM scheduled_announcements WHERE status = 'PENDING' AND scheduled_for <= ?")) {
            ps.setLong(1, now);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("id");
                    String cat = rs.getString("category");
                    String payload = rs.getString("payload_json");
                    String[] parts = payload.split("\n---\n", 2);
                    String title = parts.length > 0 ? parts[0] : "Announcement";
                    String body = parts.length > 1 ? parts[1] : "";
                    boolean ingame = rs.getBoolean("target_ingame");
                    String role = rs.getString("role_ping");
                    String author = rs.getString("created_by");

                    try (PreparedStatement upd = conn.prepareStatement(
                            "UPDATE scheduled_announcements SET status = 'SENT' WHERE id = ? AND status = 'PENDING'")) {
                        upd.setLong(1, id);
                        if (upd.executeUpdate() > 0) {
                            publishNow(jda, cat, title, body, role, ingame, author);
                        }
                    }
                }
            }
        } catch (Exception e) {
            logger.log(Level.WARNING, "Error polling scheduled announcements", e);
        }
    }

    private void publishNow(JDA jda, String category, String title, String body,
                            String roleId, boolean ingame, String author) {
        String channelId = config.getChannelId("announcements");
        if (jda != null && channelId != null && !channelId.isBlank()) {
            GuildMessageChannel ch = jda.getChannelById(GuildMessageChannel.class, channelId);
            if (ch != null) {
                YamlConfiguration currentTemplates = this.templates;
                String prefix = messages.discord("announcement.prefix-" + category.toLowerCase(Locale.ROOT), Map.of());
                String hex = currentTemplates != null ? currentTemplates.getString("categories." + category + ".color", "#3498DB") : "#3498DB";
                EmbedBuilder eb = new EmbedBuilder()
                        .setTitle(messages.discord("announcement.embed-title", Map.of("category", prefix, "title", title)))
                        .setDescription(body)
                        .setColor(parseColor(hex))
                        .setFooter(messages.discord("announcement.embed-footer", Map.of("author", author)))
                        .setTimestamp(Instant.now());

                var action = ch.sendMessageEmbeds(eb.build())
                        .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class));
                if (roleId != null && !roleId.isBlank() && isAllowedRole(roleId)) {
                    action.setContent("<@&" + roleId + ">").mentionRoles(roleId);
                }
                action.queue(null, err -> logger.warning("Failed to send announcement to " + channelId + ": " + err.getMessage()));
            } else {
                logger.warning("Announcement channel not found for ID: " + channelId);
            }
        }
        if (ingame) {
            scheduler.runGlobal(() -> Bukkit.broadcast(messages.minecraft("announcement.ingame", Map.of("title", title))));
        }
    }

    private boolean isAllowedRole(String roleId) {
        if (!SNOWFLAKE_PATTERN.matcher(roleId).matches()) return false;
        YamlConfiguration currentTemplates = this.templates;
        if (currentTemplates == null) return true;
        List<String> whitelist = currentTemplates.getStringList("allowed-role-ids");
        return whitelist.isEmpty() || whitelist.contains(roleId);
    }

    private static Color parseColor(String hex) {
        try {
            return Color.decode(hex != null && hex.startsWith("#") ? hex : "#" + hex);
        } catch (Exception ignored) {
            return new Color(0x3498DB);
        }
    }

    public static Optional<Long> parseDelaySeconds(String raw) {
        if (raw == null || raw.isBlank() || "0".equals(raw.trim())) return Optional.of(0L);
        Matcher m = DELAY_PATTERN.matcher(raw.trim());
        if (!m.matches()) return Optional.empty();
        long amount = Long.parseLong(m.group(1));
        String unit = m.group(2).toLowerCase(Locale.ROOT);
        return switch (unit) {
            case "", "s" -> Optional.of(amount);
            case "m" -> Optional.of(amount * 60L);
            case "h" -> Optional.of(amount * 3600L);
            case "d" -> Optional.of(amount * 86400L);
            default -> Optional.empty();
        };
    }
}
