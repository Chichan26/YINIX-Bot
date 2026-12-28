package net.yinix.network.linking;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.UserSnowflake;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.yinix.network.api.LinkingService;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.AuditService;
import net.yinix.network.core.IdentityResolver;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.messages.MessageCatalog;
import net.yinix.network.storage.DatabaseManager;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Step 3: Account Linking (/link, /link confirm|deny, /unlink) for Java & Floodgate/Bedrock.
 */
public final class AccountLinkingService extends ListenerAdapter implements LinkingService, CommandExecutor, TabCompleter {
    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private final SecureRandom random = new SecureRandom();

    private final ConfigManager config;
    private final DatabaseManager db;
    private final SchedulerUtil scheduler;
    private final IdentityResolver identity;
    private final AuditService audit;
    private final MessageCatalog messages;
    private volatile JDA jda;

    private final Map<UUID, String> mcToDiscord = new ConcurrentHashMap<>();
    private final Map<String, UUID> discordToMc = new ConcurrentHashMap<>();
    private final Cache<String, PendingCode> activeCodes = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(30))
            .maximumSize(2000)
            .build();
    private final Cache<UUID, PendingConfirm> pendingConfirms = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(30))
            .maximumSize(2000)
            .build();
    private final Cache<String, AttemptWindow> failedAttempts = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofHours(1))
            .maximumSize(5000)
            .build();

    private record PendingCode(UUID mcUuid, String code, long expiresAt) {}
    private record PendingConfirm(UUID mcUuid, String discordId, String discordTag, long expiresAt) {}
    private static final class AttemptWindow {
        int count;
        long windowStart;
        long lockedUntil;
    }

    public AccountLinkingService(ConfigManager config, DatabaseManager db, SchedulerUtil scheduler,
                                 IdentityResolver identity, AuditService audit, MessageCatalog messages) {
        this.config = config;
        this.db = db;
        this.scheduler = scheduler;
        this.identity = identity;
        this.audit = audit;
        this.messages = messages;
        loadCache();
    }

    private void loadCache() {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT mc_uuid, discord_id FROM linked_accounts");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                UUID uuid = UUID.fromString(rs.getString("mc_uuid"));
                String did = rs.getString("discord_id");
                mcToDiscord.put(uuid, did);
                discordToMc.put(did, uuid);
            }
        } catch (Exception ignored) {
        }
    }

    public void registerDiscord(JDA jda) {
        this.jda = jda;
        if (jda == null) return;
        jda.addEventListener(this);
        // Post or update Link Account button panel without duplicating on restart
        String linkChId = config.getChannelId("link-account");
        if (linkChId != null && !linkChId.isBlank()) {
            try {
                TextChannel ch = jda.getTextChannelById(linkChId);
                if (ch != null) {
                    EmbedBuilder eb = new EmbedBuilder()
                            .setTitle(messages.discord("link.embed-title", Map.of()))
                            .setDescription(messages.discord("link.embed-description", Map.of()))
                            .setColor(0x2ECC71);
                    Button btn = Button.primary("yinix:link:start", messages.discord("link.button-link", Map.of()));
                    String selfId = jda.getSelfUser().getId();
                    ch.getHistory().retrievePast(15).queue(history -> {
                        Message existing = history.stream()
                                .filter(m -> m.getAuthor().getId().equals(selfId))
                                .filter(m -> m.getButtons().stream().anyMatch(b -> "yinix:link:start".equals(b.getId())))
                                .findFirst().orElse(null);
                        if (existing != null) {
                            existing.editMessageEmbeds(eb.build()).setActionRow(btn).queue(null, err -> {});
                        } else {
                            ch.sendMessageEmbeds(eb.build()).addActionRow(btn).queue(null, err -> {});
                        }
                    }, err -> ch.sendMessageEmbeds(eb.build()).addActionRow(btn).queue(null, ignored -> {}));
                }
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        if (!"yinix:link:start".equals(event.getComponentId())) return;
        if (discordToMc.containsKey(event.getUser().getId())) {
            event.reply(messages.discord("link.already-linked", Map.of())).setEphemeral(true).queue();
            return;
        }
        Modal modal = Modal.create("yinix:link:modal", messages.discord("link.modal-title", Map.of()))
                .addActionRow(TextInput.create("mc_name", messages.discord("link.username-label", Map.of()), TextInputStyle.SHORT)
                        .setRequired(true)
                        .setPlaceholder(messages.discord("link.username-placeholder", Map.of()))
                        .build())
                .build();
        event.replyModal(modal).queue();
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        if (!"yinix:link:modal".equals(event.getModalId())) return;
        String discordId = event.getUser().getId();
        if (discordToMc.containsKey(discordId)) {
            event.reply(messages.discord("link.already-linked", Map.of())).setEphemeral(true).queue();
            return;
        }
        String name = event.getValue("mc_name").getAsString().trim();
        Player target = Bukkit.getPlayerExact(name);
        if (target == null || !target.isOnline()) {
            event.reply(messages.discord("link.player-offline", Map.of("player", name))).setEphemeral(true).queue();
            return;
        }
        if (mcToDiscord.containsKey(target.getUniqueId())) {
            event.reply(messages.discord("link.already-linked-target", Map.of())).setEphemeral(true).queue();
            return;
        }
        String tag = event.getUser().getName();
        long expirySec = Math.max(30L, config.getLong("linking.code-expiry-seconds", 300));
        long expires = Instant.now().plusSeconds(expirySec).toEpochMilli();
        pendingConfirms.put(target.getUniqueId(), new PendingConfirm(target.getUniqueId(), discordId, tag, expires));
        scheduler.runEntity(target, () -> {
            target.sendMessage(messages.minecraft("link.request-player", Map.of("discord", tag)));
            target.sendMessage(messages.minecraft("link.confirm-instructions", Map.of()));
        }, null);
        event.reply(messages.discord("link.request-sent", Map.of("player", target.getName())))
                .setEphemeral(true).queue();
    }

    @Override
    public Optional<UUID> getMinecraftUuid(String discordId) {
        return Optional.ofNullable(discordToMc.get(discordId));
    }

    @Override
    public Optional<String> getDiscordId(UUID mcUuid) {
        return Optional.ofNullable(mcToDiscord.get(mcUuid));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if ("unlink".equalsIgnoreCase(command.getName())) return handleUnlink(sender, args);
        if (!(sender instanceof Player player)) {
            sender.sendMessage(messages.minecraft("link.only-players", Map.of()));
            return true;
        }
        if (args.length == 1 && "confirm".equalsIgnoreCase(args[0])) {
            PendingConfirm pc = pendingConfirms.asMap().remove(player.getUniqueId());
            if (pc == null || Instant.now().toEpochMilli() > pc.expiresAt()) {
                player.sendMessage(messages.minecraft("link.no-pending", Map.of()));
                return true;
            }
            if (mcToDiscord.containsKey(player.getUniqueId()) || discordToMc.containsKey(pc.discordId())) {
                player.sendMessage(messages.minecraft("link.duplicate-pending", Map.of()));
                return true;
            }
            String type = identity.resolveType(player.getUniqueId()).name();
            UUID uuid = player.getUniqueId();
            String playerName = player.getName();
            scheduler.runAsync(() -> {
                try (Connection conn = db.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "INSERT INTO linked_accounts (mc_uuid, discord_id, discord_tag, account_type, linked_at) VALUES (?, ?, ?, ?, ?)")) {
                    ps.setString(1, uuid.toString());
                    ps.setString(2, pc.discordId());
                    ps.setString(3, pc.discordTag());
                    ps.setString(4, type);
                    ps.setLong(5, Instant.now().toEpochMilli());
                    ps.executeUpdate();
                    mcToDiscord.put(uuid, pc.discordId());
                    discordToMc.put(pc.discordId(), uuid);
                    syncLinkedRole(pc.discordId(), true);
                    audit.logAsync(uuid.toString(), playerName, "GAME", "LINK_CONFIRM", pc.discordId(), "tag=" + pc.discordTag() + ", type=" + type);
                    scheduler.runEntity(player, () -> player.sendMessage(messages.minecraft("link.success", Map.of("discord", pc.discordTag()))), null);
                } catch (Exception e) {
                    scheduler.runEntity(player, () -> player.sendMessage(messages.minecraft("common.generic-error", Map.of())), null);
                }
            });
            return true;
        }
        if (args.length == 1 && "deny".equalsIgnoreCase(args[0])) {
            pendingConfirms.invalidate(player.getUniqueId());
            player.sendMessage(messages.minecraft("link.cancelled", Map.of()));
            return true;
        }
        if (mcToDiscord.containsKey(player.getUniqueId())) {
            player.sendMessage(messages.minecraft("link.already-player", Map.of("player", player.getName())));
            return true;
        }
        String code = generateCode();
        long expirySec = Math.max(30L, config.getLong("linking.code-expiry-seconds", 300));
        long expires = Instant.now().plusSeconds(expirySec).toEpochMilli();
        activeCodes.put(code, new PendingCode(player.getUniqueId(), code, expires));
        player.sendMessage(messages.minecraft("link.code-ready", Map.of("code", code)));
        player.sendMessage(messages.minecraft("link.code-instructions", Map.of("code", code)));
        return true;
    }

    private boolean handleUnlink(CommandSender sender, String[] args) {
        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(messages.minecraft("link.unlink-usage", Map.of()));
                return true;
            }
            if (!player.hasPermission("yinix.unlink")) {
                player.sendMessage(messages.minecraft("link.no-permission", Map.of()));
                return true;
            }
            unlinkUuid(player.getUniqueId(), player.getUniqueId().toString(), player.getName());
            player.sendMessage(messages.minecraft("link.unlinked-self", Map.of()));
            return true;
        }
        if (!sender.hasPermission("yinix.unlink.others")) {
            sender.sendMessage(messages.minecraft("link.no-permission-others", Map.of()));
            return true;
        }
        OfflinePlayer target = resolveCachedPlayer(args[0]);
        if (target == null) {
            sender.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of()));
            return true;
        }
        unlinkUuid(target.getUniqueId(), sender.getName(), sender.getName());
        sender.sendMessage(messages.minecraft("link.unlinked", Map.of("player", target.getName() != null ? target.getName() : args[0])));
        return true;
    }

    private void unlinkUuid(UUID uuid, String actorUuid, String actorName) {
        String oldDiscord = mcToDiscord.remove(uuid);
        if (oldDiscord != null) {
            discordToMc.remove(oldDiscord);
            syncLinkedRole(oldDiscord, false);
        }
        scheduler.runAsync(() -> {
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement("DELETE FROM linked_accounts WHERE mc_uuid = ?")) {
                ps.setString(1, uuid.toString());
                ps.executeUpdate();
            } catch (Exception ignored) {}
        });
        audit.logAsync(actorUuid, actorName, "GAME", "UNLINK", uuid.toString(), "oldDiscord=" + oldDiscord);
    }

    private void syncLinkedRole(String discordId, boolean add) {
        JDA current = this.jda;
        String roleId = config.getString("linking.linked-role-id", "");
        if (current == null || roleId == null || roleId.isBlank()) return;
        for (Guild guild : current.getGuilds()) {
            Role role = guild.getRoleById(roleId.trim());
            if (role == null) continue;
            if (add) {
                guild.addRoleToMember(UserSnowflake.fromId(discordId), role).queue(null, err -> {});
            } else {
                guild.removeRoleFromMember(UserSnowflake.fromId(discordId), role).queue(null, err -> {});
            }
        }
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if (!"link".equals(event.getName())) return;
        String allowedChannel = config.getChannelId("link-account");
        if (allowedChannel != null && !allowedChannel.isBlank() && !event.getChannel().getId().equals(allowedChannel)) {
            event.reply(messages.discord("link.use-channel", Map.of("channel", allowedChannel))).setEphemeral(true).queue();
            return;
        }
        String discordId = event.getUser().getId();
        if (discordToMc.containsKey(discordId)) {
            event.reply(messages.discord("link.linked-minecraft", Map.of())).setEphemeral(true).queue();
            return;
        }
        long now = Instant.now().toEpochMilli();
        int maxFailed = Math.max(1, config.getInt("linking.max-failed-attempts", 5));
        long lockoutMs = Math.max(30L, config.getLong("linking.lockout-seconds", 600)) * 1000L;
        long expiryMs = Math.max(30L, config.getLong("linking.code-expiry-seconds", 300)) * 1000L;

        AttemptWindow win = failedAttempts.get(discordId, k -> new AttemptWindow());
        synchronized (win) {
            if (win.lockedUntil > now) {
                event.reply(messages.discord("link.rate-limited", Map.of())).setEphemeral(true).queue();
                return;
            }
            String code = event.getOption("code").getAsString().trim().toUpperCase();
            PendingCode pc = activeCodes.asMap().remove(code);
            if (pc == null || now > pc.expiresAt()) {
                if (now - win.windowStart > lockoutMs) {
                    win.windowStart = now;
                    win.count = 0;
                }
                win.count++;
                if (win.count >= maxFailed) {
                    win.lockedUntil = now + lockoutMs;
                }
                event.reply(messages.discord("link.invalid-code", Map.of())).setEphemeral(true).queue();
                return;
            }

            String tag = event.getUser().getName();
            pendingConfirms.put(pc.mcUuid(), new PendingConfirm(pc.mcUuid(), discordId, tag, now + expiryMs));
            Player p = Bukkit.getPlayer(pc.mcUuid());
            if (p != null && p.isOnline()) {
                scheduler.runEntity(p, () -> {
                    p.sendMessage(messages.minecraft("link.request-player", Map.of("discord", tag)));
                    p.sendMessage(messages.minecraft("link.confirm-instructions", Map.of()));
                }, null);
            }
            event.reply(messages.discord("link.code-matched", Map.of())).setEphemeral(true).queue();
        }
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

    private String generateCode() {
        StringBuilder sb = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            sb.append(CODE_CHARS.charAt(random.nextInt(CODE_CHARS.length())));
        }
        return sb.toString();
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if ("link".equalsIgnoreCase(command.getName()) && args.length == 1) {
            return List.of("confirm", "deny").stream()
                    .filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        }
        if ("unlink".equalsIgnoreCase(command.getName()) && args.length == 1 && sender.hasPermission("yinix.unlink.others")) {
            return Bukkit.getOnlinePlayers().stream().map(Player::getName)
                    .filter(n -> n.toLowerCase().startsWith(args[0].toLowerCase())).toList();
        }
        return List.of();
    }
}
