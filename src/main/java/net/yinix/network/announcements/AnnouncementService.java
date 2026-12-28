package net.yinix.network.announcements;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.kyori.adventure.text.Component;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.AuditService;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.storage.DatabaseManager;
import net.yinix.network.messages.MessageCatalog;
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
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Step 1: Discord slash command (/announce) + modal + editable templates + scheduling.
 */
public final class AnnouncementService extends ListenerAdapter {
    private static final List<String> CATEGORIES = List.of(
            "MAINTENANCE", "DOWNTIME", "EVENT", "UPDATE",
            "CHANGELOG", "GIVEAWAY", "STAFF_RECRUITMENT", "SPONSOR"
    );

    private final Plugin plugin;
    private final ConfigManager config;
    private final DatabaseManager db;
    private final SchedulerUtil scheduler;
    private final AuditService audit;
    private final Logger logger;
    private final MessageCatalog messages;
    private YamlConfiguration templates;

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
        // Poll scheduled announcements every 15 seconds
        Bukkit.getAsyncScheduler().runAtFixedRate(plugin, task -> pollScheduled(jda),
                15, 15, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if (!"announce".equals(event.getName())) return;
        if (event.getMember() == null || !event.getMember().hasPermission(Permission.MANAGE_SERVER)) {
            event.reply(messages.discord("announcement.no-permission", java.util.Map.of())).setEphemeral(true).queue();
            return;
        }
        String category = event.getOption("category") != null
                ? event.getOption("category").getAsString() : "UPDATE";

        Modal modal = Modal.create("yinix:announce:" + category, messages.discord("announcement.modal-title", java.util.Map.of("category", category)))
                .addActionRow(TextInput.create("title", messages.discord("announcement.title-label", java.util.Map.of()), TextInputStyle.SHORT).setRequired(true).build())
                .addActionRow(TextInput.create("body", messages.discord("announcement.body-label", java.util.Map.of()), TextInputStyle.PARAGRAPH).setRequired(true).build())
                .addActionRow(TextInput.create("schedule", messages.discord("announcement.schedule-label", java.util.Map.of()), TextInputStyle.SHORT)
                        .setRequired(false).setValue(messages.discord("announcement.schedule-default", java.util.Map.of())).build())
                .addActionRow(TextInput.create("role", messages.discord("announcement.role-label", java.util.Map.of()), TextInputStyle.SHORT)
                        .setRequired(false).build())
                .addActionRow(TextInput.create("ingame", messages.discord("announcement.ingame-label", java.util.Map.of()), TextInputStyle.SHORT)
                        .setRequired(false).setValue(messages.discord("announcement.ingame-default", java.util.Map.of())).build())
                .build();
        event.replyModal(modal).queue();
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

        long delaySec = parseDelaySeconds(delayRaw);
        long sendAt = Instant.now().plusSeconds(delaySec).toEpochMilli();

        if (delaySec <= 0) {
            publishNow(event.getJDA(), category, title, body, roleId, ingame, event.getUser().getAsTag());
            event.reply(messages.discord("announcement.published", java.util.Map.of())).setEphemeral(true).queue();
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
                    ps.setString(7, event.getUser().getAsTag());
                    ps.executeUpdate();
                } catch (Exception e) {
                    logger.log(Level.WARNING, "Failed to schedule announcement", e);
                }
            });
            event.reply(messages.discord("announcement.scheduled", java.util.Map.of("timestamp", Long.toString(sendAt / 1000))))
                    .setEphemeral(true).queue();
        }
        audit.logAsync(event.getUser().getId(), event.getUser().getAsTag(), "DISCORD",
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
                String prefix = messages.discord("announcement.prefix-" + category.toLowerCase(java.util.Locale.ROOT), java.util.Map.of());
                String hex = templates.getString("categories." + category + ".color", "#3498DB");
                EmbedBuilder eb = new EmbedBuilder()
                        .setTitle(messages.discord("announcement.embed-title", java.util.Map.of("category", prefix, "title", title)))
                        .setDescription(body)
                        .setColor(Color.decode(hex))
                        .setFooter(messages.discord("announcement.embed-footer", java.util.Map.of("author", author)))
                        .setTimestamp(Instant.now());

                var action = ch.sendMessageEmbeds(eb.build())
                        .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class));
                if (roleId != null && !roleId.isBlank()) {
                    action.setContent("<@&" + roleId + ">").mentionRoles(roleId);
                }
                action.queue(null, err -> logger.warning("Failed to send announcement to " + channelId + ": " + err.getMessage()));
            } else {
                logger.warning("Announcement channel not found for ID: " + channelId);
            }
        }
        if (ingame) {
            Bukkit.broadcast(messages.minecraft("announcement.ingame", java.util.Map.of("title", title)));
        }
    }

    private long parseDelaySeconds(String raw) {
        if (raw == null || raw.isBlank() || "0".equals(raw)) return 0;
        try {
            if (raw.endsWith("m")) return Long.parseLong(raw.substring(0, raw.length() - 1)) * 60;
            if (raw.endsWith("h")) return Long.parseLong(raw.substring(0, raw.length() - 1)) * 3600;
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
