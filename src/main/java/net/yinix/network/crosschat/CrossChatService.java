package net.yinix.network.crosschat;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Webhook;
import net.dv8tion.jda.api.entities.WebhookClient;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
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
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.messages.MessageCatalog;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.awt.Color;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.regex.Pattern;

/**
 * Step 2: Bidirectional Cross-Chat (Survival & Duels) with mention/formatting stripping,
 * loop prevention, rate-limited outbound queue, cached webhooks, and Mute/Filter integration.
 */
public final class CrossChatService extends ListenerAdapter implements Listener {
    private static final Pattern LEGACY_CODES = Pattern.compile("(?i)[§&][0-9A-FK-ORX]");

    private final ConfigManager config;
    private final EventBus eventBus;
    private final SchedulerUtil scheduler;
    private final MessageCatalog messages;
    private final BlockingQueue<OutboundMessage> outboundQueue = new LinkedBlockingQueue<>(256);
    private final ExecutorService io = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "YINIX-CrossChat-IO");
        t.setDaemon(true);
        return t;
    });
    private final Cache<UUID, String> heads = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofHours(6))
            .maximumSize(1000)
            .build();
    private final Cache<UUID, String> skinFingerprints = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofHours(6))
            .maximumSize(1000)
            .build();
    private final Map<String, WebhookClient<Message>> webhookClients = new ConcurrentHashMap<>();
    private final Set<String> resolvingWebhooks = ConcurrentHashMap.newKeySet();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    private volatile JDA jda;
    private volatile MuteService muteService;
    private volatile ChatFilterService chatFilter;
    private volatile LinkingService linkingService;

    private record OutboundMessage(String channelId, String text, String name, String avatar) {}
    public record GameChatEvent(String gamemode, Player player, String plainText) {}
    public record DiscordChatEvent(String gamemode, String authorName, String discordUserId, String plainText) {}

    public CrossChatService(ConfigManager config, EventBus eventBus, SchedulerUtil scheduler, MessageCatalog messages) {
        this.config = config;
        this.eventBus = eventBus;
        this.scheduler = scheduler;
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
                if (channel == null) {
                    Bukkit.getLogger().warning("Cross-chat channel " + channelKey + " is missing or inaccessible.");
                    continue;
                }
                var self = channel.getGuild().getSelfMember();
                for (Permission permission : java.util.List.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS, Permission.MANAGE_WEBHOOKS)) {
                    if (!self.hasPermission(channel, permission)) {
                        Bukkit.getLogger().warning("Cross-chat channel " + channelKey + " is missing Discord permission: " + permission.getName());
                    }
                }
            }
        }
    }

    public void shutdown() {
        webhookClients.clear();
        resolvingWebhooks.clear();
        io.shutdownNow();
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
            String head = heads.getIfPresent(player.getUniqueId());
            outboundQueue.offer(new OutboundMessage(channelId, relay, player.getName(), head != null ? head : defaultHead()));
            refreshHead(player);
        }
        eventBus.publish(new GameChatEvent(mode, player, plain));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        refreshHead(event.getPlayer());
        if (!config.getBoolean("join-teleport.enabled", true)) {
            relayPresence(event.getPlayer(), event.getPlayer().getWorld(), true);
        }
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        String prevMode = resolveGamemode(event.getFrom());
        String nextMode = resolveGamemode(event.getPlayer().getWorld());
        if (prevMode != null && !prevMode.equals(nextMode)) {
            relayPresence(event.getPlayer(), event.getFrom(), false);
        }
        if (nextMode != null && !nextMode.equals(prevMode)) {
            relayPresence(event.getPlayer(), event.getPlayer().getWorld(), true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        relayPresence(event.getPlayer(), event.getPlayer().getWorld(), false);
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

    private void relayPresence(Player player, World world, boolean joining) {
        String mode = resolveGamemode(world);
        if (mode == null) return;
        String key = "Survival".equals(mode) ? "survival" : "duels";
        String channelId = channelForMode(mode);
        if (channelId == null || channelId.isBlank() || jda == null) return;
        String action = joining ? "join" : "leave";
        String line = messages.discord("crosschat." + key + "-" + action, Map.of("player", player.getName()));
        int fallback = joining ? ("Survival".equals(mode) ? 0x80CBC4 : 0xFF5370) : 0xB0BEC5;
        int color = config.getColor("discord.cross-chat.colors." + (joining ? ("Survival".equals(mode) ? "survival-join" : "duels-join") : "leave"), fallback);
        String footer = messages.discord("crosschat." + key + "-" + action + "-footer", Map.of());
        String cachedHead = heads.getIfPresent(player.getUniqueId());
        String avatar = cachedHead != null ? cachedHead : defaultHead();
        String footerIcon = config.getText("discord.cross-chat.footer-icon-url", "");
        EmbedBuilder eb = new EmbedBuilder().setTitle(player.getName()).setDescription(line)
                .setThumbnail(avatar).setColor(new Color(color))
                .setFooter(footer, footerIcon.isBlank() ? null : footerIcon)
                .setTimestamp(Instant.now());
        String icon = config.getText("discord.cross-chat." + key + "." + action + "-icon-url", "");
        if (!icon.isBlank()) {
            eb.setAuthor(messages.discord(joining ? "crosschat.presence-joined" : "crosschat.presence-left", Map.of()), null, icon);
        }
        TextChannel channel = jda.getTextChannelById(channelId);
        if (channel != null) channel.sendMessageEmbeds(eb.build()).setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)).queue(null, e -> {});
    }

    private void refreshHead(Player player) {
        String skin = null;
        try {
            var skinUrl = player.getPlayerProfile().getTextures().getSkin();
            if (skinUrl != null) skin = skinUrl.toString();
        } catch (Exception ignored) {}
        String skinTexture = skin;
        UUID uuid = player.getUniqueId();
        String fingerprint = skinTexture == null ? "default" : skinTexture;
        String previous = skinFingerprints.getIfPresent(uuid);
        if (fingerprint.equals(previous)) return;
        skinFingerprints.put(uuid, fingerprint);
        io.execute(() -> {
            String identifier = skinTexture == null ? uuid.toString() : skinTexture.substring(skinTexture.lastIndexOf('/') + 1);
            String headUrl = skinTexture == null
                    ? defaultHead()
                    : config.getText("discord.cross-chat.head-service-url", "https://mc-heads.net/avatar/{uuid}/64.png")
                            .replace("{uuid}", identifier).replace("{skin}", skinTexture);
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(headUrl)).timeout(Duration.ofSeconds(5)).GET().build();
                HttpResponse<Void> response = http.send(req, HttpResponse.BodyHandlers.discarding());
                heads.put(uuid, response.statusCode() >= 200 && response.statusCode() < 300 ? headUrl : defaultHead());
            } catch (Exception ignored) {
                heads.put(uuid, defaultHead());
            }
        });
    }

    private String defaultHead() {
        return config.getText("discord.cross-chat.default-head-url", "https://mc-heads.net/avatar/MHF_Steve/64.png");
    }

    private void sendWebhookOrBot(TextChannel channel, OutboundMessage msg) {
        if ("SYSTEM".equals(msg.name())) {
            channel.sendMessage(msg.text()).setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)).queue(null, e -> {});
            return;
        }
        WebhookClient<Message> cached = webhookClients.get(channel.getId());
        if (cached != null) {
            sendViaClient(channel, cached, msg);
            return;
        }
        if (!resolvingWebhooks.add(channel.getId())) {
            fallbackBot(channel, msg);
            return;
        }
        String webhookName = messages.discord("crosschat.webhook-name", Map.of());
        channel.retrieveWebhooks().queue(hooks -> {
            Webhook existing = hooks.stream()
                    .filter(w -> webhookName.equals(w.getName()) || "YINIX Network CrossChat".equals(w.getName()))
                    .findFirst().orElse(null);
            if (existing != null) {
                WebhookClient<Message> client = createAndCacheClient(channel, existing);
                resolvingWebhooks.remove(channel.getId());
                if (client != null) sendViaClient(channel, client, msg);
                else fallbackBot(channel, msg);
            } else {
                channel.createWebhook(webhookName).queue(created -> {
                    WebhookClient<Message> client = createAndCacheClient(channel, created);
                    resolvingWebhooks.remove(channel.getId());
                    if (client != null) sendViaClient(channel, client, msg);
                    else fallbackBot(channel, msg);
                }, e -> {
                    resolvingWebhooks.remove(channel.getId());
                    fallbackBot(channel, msg);
                });
            }
        }, e -> {
            resolvingWebhooks.remove(channel.getId());
            fallbackBot(channel, msg);
        });
    }

    private WebhookClient<Message> createAndCacheClient(TextChannel channel, Webhook webhook) {
        if (webhook.getToken() == null || webhook.getToken().isBlank()) return null;
        return webhookClients.computeIfAbsent(channel.getId(),
                id -> WebhookClient.createClient(webhook.getJDA(), webhook.getId(), webhook.getToken()));
    }

    private void sendViaClient(TextChannel channel, WebhookClient<Message> client, OutboundMessage msg) {
        try {
            client.sendMessage(msg.text()).setUsername(msg.name()).setAvatarUrl(msg.avatar())
                    .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class))
                    .queue(null, e -> {
                        webhookClients.remove(channel.getId(), client);
                        fallbackBot(channel, msg);
                    });
        } catch (Exception ignored) {
            webhookClients.remove(channel.getId(), client);
            fallbackBot(channel, msg);
        }
    }

    private void fallbackBot(TextChannel channel, OutboundMessage msg) {
        channel.sendMessage(messages.discord("crosschat.fallback", Map.of("player", msg.name(), "message", msg.text())))
                .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)).queue(null, e -> {});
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

        // Enforce chat filter for all Discord users (linked or unlinked)
        if (chatFilter != null && chatFilter.evaluate(sanitized).flagged()) {
            event.getMessage().delete().queue(null, err -> {});
            return;
        }

        // Enforce linked account mutes
        if (linkingService != null && muteService != null) {
            Optional<UUID> linkedUuid = linkingService.getMinecraftUuid(event.getAuthor().getId());
            if (linkedUuid.isPresent() && muteService.isMuted(linkedUuid.get())) {
                event.getMessage().delete().queue(null, err -> {});
                return;
            }
        }

        String authorName = event.getMember() != null ? event.getMember().getEffectiveName() : event.getAuthor().getName();
        Component mcMsg = messages.minecraft("crosschat.discord-in", Map.of("mode", mode, "player", authorName, "message", sanitized));

        for (Player p : Bukkit.getOnlinePlayers()) {
            scheduler.runEntity(p, () -> {
                if (p.isOnline() && mode.equals(resolveGamemode(p.getWorld()))) {
                    p.sendMessage(mcMsg);
                }
            }, null);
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
