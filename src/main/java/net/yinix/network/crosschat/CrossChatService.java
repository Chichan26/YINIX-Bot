package net.yinix.network.crosschat;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.Webhook;
import net.dv8tion.jda.api.entities.WebhookClient;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.yinix.network.api.ChatFilterService;
import net.yinix.network.api.LinkingService;
import net.yinix.network.api.MuteService;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.EventBus;
import net.yinix.network.messages.MessageCatalog;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.EnumSet;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.awt.Color;
import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Step 2: Bidirectional Cross-Chat (Survival & Duels) with mention/formatting stripping,
 * loop prevention, rate-limited outbound queue, and Mute/Filter integration.
 */
public final class CrossChatService extends ListenerAdapter implements Listener {
    private static final Pattern LEGACY_CODES = Pattern.compile("(?i)[§&][0-9A-FK-ORX]");

    private final ConfigManager config;
    private final EventBus eventBus;
    private final MessageCatalog messages;
    private final BlockingQueue<OutboundMessage> outboundQueue = new LinkedBlockingQueue<>(256);
    private final ExecutorService io = Executors.newFixedThreadPool(3, r -> { Thread t = new Thread(r, "YINIX-CrossChat-IO"); t.setDaemon(true); return t; });
    private final Map<UUID, String> heads = new ConcurrentHashMap<>();
    private final Map<UUID, String> skinFingerprints = new ConcurrentHashMap<>();
    private final Map<String, WebhookClient<Message>> webhookClients = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(4)).build();

    private volatile JDA jda;
    private volatile MuteService muteService;
    private volatile ChatFilterService chatFilter;
    private volatile LinkingService linkingService;

    private record OutboundMessage(String channelId, String text, String name, String avatar) {}
    public record GameChatEvent(String gamemode, Player player, String plainText) {}
    public record DiscordChatEvent(String gamemode, String authorName, String discordUserId, String plainText) {}

    public CrossChatService(ConfigManager config, EventBus eventBus, MessageCatalog messages) {
        this.config = config;
        this.eventBus = eventBus;
        this.messages = messages;
    }

    public void setModerationHooks(MuteService muteService, ChatFilterService chatFilter, LinkingService linkingService) {
        this.muteService = muteService;
        this.chatFilter = chatFilter;
        this.linkingService = linkingService;
    }

    public void registerDiscord(JDA jda) {
        this.jda = jda;
        if (jda != null) {
            jda.addEventListener(this);
            for (String channelKey : java.util.List.of("survival-chat", "duels-chat")) {
                String channelId = config.getChannelId(channelKey);
                if (channelId == null || channelId.isBlank()) continue;
                TextChannel channel = jda.getTextChannelById(channelId);
                if (channel == null) { Bukkit.getLogger().warning("Cross-chat channel " + channelKey + " is missing or inaccessible."); continue; }
                var self = channel.getGuild().getSelfMember();
                for (Permission permission : java.util.List.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS, Permission.MANAGE_WEBHOOKS)) {
                    if (!self.hasPermission(channel, permission)) Bukkit.getLogger().warning("Cross-chat channel " + channelKey + " is missing Discord permission: " + permission.getName());
                }
            }
        }
    }

    public void flushOutbound() {
        JDA current = this.jda;
        if (current == null) return;
        int sent = 0;
        OutboundMessage msg;
        while (sent < 5 && (msg = outboundQueue.poll()) != null) {
            TextChannel ch = current.getTextChannelById(msg.channelId());
            if (ch != null) {
                sendWebhookOrBot(ch, msg);
            }
            sent++;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        String mode = resolveGamemode(player.getWorld());
        if (mode == null) return;

        String plain = PlainTextComponentSerializer.plainText().serialize(event.message());
        String channelId = channelForMode(mode);
        if (channelId != null && !channelId.isBlank()) {
            String safe = sanitizeForDiscord(plain);
            String relay = messages.discord("crosschat.chat", Map.of("mode", mode, "player", player.getName(), "message", safe));
            outboundQueue.offer(new OutboundMessage(channelId, relay, player.getName(), heads.getOrDefault(player.getUniqueId(), defaultHead())));
            refreshHead(player);
        }
        eventBus.publish(new GameChatEvent(mode, player, plain));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        refreshHead(event.getPlayer());
        relayPresence(event.getPlayer(), true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        relayPresence(event.getPlayer(), false);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        Component msg = event.deathMessage();
        if (msg != null) {
            String plain = PlainTextComponentSerializer.plainText().serialize(msg);
            relaySystem(event.getEntity().getWorld(), messages.discord("crosschat.death", Map.of("message", sanitizeForDiscord(plain))));
        }
    }

    private void relaySystem(World world, String text) {
        String mode = resolveGamemode(world);
        if (mode == null) return;
        String channelId = channelForMode(mode);
        if (channelId != null && !channelId.isBlank()) {
            outboundQueue.offer(new OutboundMessage(channelId, messages.discord("crosschat.system", Map.of("mode", mode, "message", text)), "SYSTEM", null));
        }
    }

    private void relayPresence(Player player, boolean joining) {
        String mode = resolveGamemode(player.getWorld()); if (mode == null) return;
        String key = "Survival".equals(mode) ? "survival" : "duels";
        String channelId = channelForMode(mode); if (channelId == null || channelId.isBlank() || jda == null) return;
        String action = joining ? "join" : "leave";
        String line = messages.discord("crosschat." + key + "-" + action, Map.of("player", player.getName()));
        int fallback = joining ? ("Survival".equals(mode) ? 0x80CBC4 : 0xFF5370) : 0xB0BEC5;
        int color = config.getColor("discord.cross-chat.colors." + (joining ? ("Survival".equals(mode) ? "survival-join" : "duels-join") : "leave"), fallback);
        String footer = messages.discord("crosschat." + key + "-" + action + "-footer", Map.of());
        String avatar = heads.getOrDefault(player.getUniqueId(), defaultHead());
        EmbedBuilder eb = new EmbedBuilder().setTitle(player.getName()).setDescription(line)
                .setThumbnail(avatar).setColor(new Color(color)).setFooter(footer, config.getText("discord.cross-chat.footer-icon-url", "").isBlank() ? null : config.getText("discord.cross-chat.footer-icon-url", "")).setTimestamp(Instant.now());
        String icon = config.getText("discord.cross-chat." + key + "." + action + "-icon-url", "");
        if (!icon.isBlank()) eb.setAuthor(messages.discord(joining ? "crosschat.presence-joined" : "crosschat.presence-left", Map.of()), null, icon);
        TextChannel channel = jda.getTextChannelById(channelId);
        if (channel != null) channel.sendMessageEmbeds(eb.build()).setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)).queue(null, e -> {});
    }

    private void refreshHead(Player player) {
        String skin = null;
        try { var skinUrl = player.getPlayerProfile().getTextures().getSkin(); if (skinUrl != null) skin = skinUrl.toString(); } catch (Exception ignored) {}
        String skinTexture = skin;
        UUID uuid = player.getUniqueId();
        String fingerprint = skinTexture == null ? "default" : skinTexture;
        if (fingerprint.equals(skinFingerprints.put(uuid, fingerprint))) return;
        io.execute(() -> {
            String identifier = skinTexture == null ? uuid.toString() : skinTexture.substring(skinTexture.lastIndexOf('/') + 1);
            String headUrl = skinTexture == null ? defaultHead() : config.getText("discord.cross-chat.head-service-url", "https://mc-heads.net/avatar/{uuid}/64.png").replace("{uuid}", identifier).replace("{skin}", skinTexture);
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(headUrl)).timeout(java.time.Duration.ofSeconds(5)).GET().build();
                HttpResponse<Void> response = http.send(req, HttpResponse.BodyHandlers.discarding());
                heads.put(uuid, response.statusCode() >= 200 && response.statusCode() < 300 ? headUrl : defaultHead());
            } catch (Exception ignored) { heads.put(uuid, defaultHead()); }
        });
    }

    private String defaultHead() { return config.getText("discord.cross-chat.default-head-url", "https://mc-heads.net/avatar/MHF_Steve/64.png"); }

    private void sendWebhookOrBot(TextChannel channel, OutboundMessage msg) {
        if ("SYSTEM".equals(msg.name())) {
            channel.sendMessage(msg.text()).setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)).queue(null, e -> {}); return;
        }
        io.execute(() -> channel.retrieveWebhooks().queue(hooks -> {
            Webhook existing = hooks.stream().filter(w -> "YINIX Network CrossChat".equals(w.getName())).findFirst().orElse(null);
            if (existing == null) channel.createWebhook(messages.discord("crosschat.webhook-name", Map.of())).queue(w -> sendWithWebhook(channel, msg, w), e -> fallbackBot(channel, msg));
            else sendWithWebhook(channel, msg, existing);
        }, e -> fallbackBot(channel, msg)));
    }

    private void sendWithWebhook(TextChannel channel, OutboundMessage msg, Webhook webhook) {
        try {
            WebhookClient<Message> client = webhookClients.computeIfAbsent(channel.getId(), id -> WebhookClient.createClient(webhook.getJDA(), webhook.getId(), webhook.getToken()));
            client.sendMessage(msg.text()).setUsername(msg.name()).setAvatarUrl(msg.avatar())
                    .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)).queue(null, e -> fallbackBot(channel, msg));
        } catch (Exception ignored) { fallbackBot(channel, msg); }
    }

    private void fallbackBot(TextChannel channel, OutboundMessage msg) {
        channel.sendMessage(messages.discord("crosschat.fallback", Map.of("player", msg.name(), "message", msg.text()))).setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)).queue(null, e -> {});
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (event.getAuthor().isBot() || event.isWebhookMessage() || !event.isFromGuild()) {
            return;
        }
        String channelId = event.getChannel().getId();
        String mode = modeForChannel(channelId);
        if (mode == null) return;

        String raw = event.getMessage().getContentDisplay();
        if (raw.isBlank()) raw = "[Attachment]";
        String sanitized = stripMinecraftFormatting(raw);
        if (sanitized.length() > 256) {
            sanitized = sanitized.substring(0, 253) + "...";
        }

        // Check linked mute & chat filter
        if (linkingService != null) {
            Optional<UUID> linkedUuid = linkingService.getMinecraftUuid(event.getAuthor().getId());
            if (linkedUuid.isPresent()) {
                if (muteService != null && muteService.isMuted(linkedUuid.get())) {
                    event.getMessage().delete().queue(null, err -> {});
                    return;
                }
                if (chatFilter != null) {
                    var res = chatFilter.evaluate(sanitized);
                    if (res.flagged()) {
                        event.getMessage().delete().queue(null, err -> {});
                        return;
                    }
                }
            }
        }

        String authorName = event.getMember() != null ? event.getMember().getEffectiveName() : event.getAuthor().getName();
        Component mcMsg = messages.minecraft("crosschat.discord-in", Map.of("mode", mode, "player", authorName, "message", sanitized));

        for (Player p : Bukkit.getOnlinePlayers()) {
            if (mode.equals(resolveGamemode(p.getWorld()))) {
                p.sendMessage(mcMsg);
            }
        }
        eventBus.publish(new DiscordChatEvent(mode, authorName, event.getAuthor().getId(), sanitized));
    }

    public String resolveGamemode(World world) {
        String name = world.getName();
        if (config.getSurvivalWorlds().contains(name)) return "Survival";
        if (config.getDuelsWorlds().contains(name)) return "Duels";
        return null;
    }

    private String channelForMode(String mode) {
        return "Survival".equals(mode) ? config.getChannelId("survival-chat") : config.getChannelId("duels-chat");
    }

    private String modeForChannel(String channelId) {
        if (channelId.equals(config.getChannelId("survival-chat"))) return "Survival";
        if (channelId.equals(config.getChannelId("duels-chat"))) return "Duels";
        return null;
    }

    public static String stripMinecraftFormatting(String input) {
        String noLegacy = LEGACY_CODES.matcher(input).replaceAll("");
        return MiniMessage.miniMessage().stripTags(noLegacy);
    }

    public static String sanitizeForDiscord(String input) {
        return input.replace("@everyone", "@\u200Beveryone")
                .replace("@here", "@\u200Bhere")
                .replace("<@&", "<@\u200B&");
    }
}
