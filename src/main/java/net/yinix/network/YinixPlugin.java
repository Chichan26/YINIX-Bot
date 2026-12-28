package net.yinix.network;

import net.dv8tion.jda.api.JDA;
import net.yinix.network.alts.AltDetectionService;
import net.yinix.network.announcements.AnnouncementService;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.AuditService;
import net.yinix.network.core.EventBus;
import net.yinix.network.core.IdentityResolver;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.crosschat.CrossChatService;
import net.yinix.network.discord.DiscordCommandRegistry;
import net.yinix.network.discord.DiscordConfigCommand;
import net.yinix.network.discord.DiscordService;
import net.yinix.network.linking.AccountLinkingService;
import net.yinix.network.messages.MessageCatalog;
import net.yinix.network.moderation.ChatFilter;
import net.yinix.network.moderation.ModerationService;
import net.yinix.network.protection.ContainerProtectionService;
import net.yinix.network.storage.DatabaseManager;
import net.yinix.network.yuna.YunaService;
import net.yinix.network.teleport.JoinTeleportService;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/** Main entry point for YINIXNetwork (Folia/CanvasMC compatible). */
public final class YinixPlugin extends JavaPlugin implements CommandExecutor, org.bukkit.command.TabCompleter {
    private ConfigManager configManager;
    private MessageCatalog messages;
    private SchedulerUtil schedulerUtil;
    private EventBus eventBus;
    private IdentityResolver identityResolver;
    private DatabaseManager databaseManager;
    private AuditService auditService;
    private DiscordService discordService;
    private DiscordCommandRegistry discordCommands;

    private AnnouncementService announcementService;
    private CrossChatService crossChatService;
    private AccountLinkingService linkingService;
    private AltDetectionService altDetectionService;
    private YunaService yunaService;
    private ChatFilter chatFilter;
    private ModerationService moderationService;
    private ContainerProtectionService containerProtectionService;
    private JoinTeleportService joinTeleportService;
    private net.yinix.network.teleport.LobbyCommandService lobbyCommandService;
    private net.yinix.network.teleport.NetworkTeleportService networkTeleportService;
    private net.yinix.network.teleport.SurvivalLocationListener survivalLocationListener;
    private net.yinix.network.teleport.LocationRepository locationRepository;

    @Override
    public void onEnable() {
        messages = new MessageCatalog(this);
        configManager = new ConfigManager(this);
        schedulerUtil = new SchedulerUtil(this);
        eventBus = new EventBus();
        identityResolver = new IdentityResolver();
        databaseManager = new DatabaseManager(getLogger());
        auditService = new AuditService(databaseManager, schedulerUtil, getLogger());
        discordService = new DiscordService(getLogger());

        try {
            databaseManager.init(configManager, getDataFolder());
        } catch (SQLException e) {
            getLogger().log(Level.SEVERE, "Database initialization failed; disabling YINIX Network.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        announcementService = new AnnouncementService(this, configManager, databaseManager, schedulerUtil, auditService, messages);
        crossChatService = new CrossChatService(configManager, eventBus, schedulerUtil, messages);
        linkingService = new AccountLinkingService(configManager, databaseManager, schedulerUtil, identityResolver, auditService, messages);
        altDetectionService = new AltDetectionService(this, configManager, databaseManager, discordService, auditService, schedulerUtil, getLogger(), messages);
        yunaService = new YunaService(this, configManager, databaseManager, discordService, identityResolver, schedulerUtil, messages);
        chatFilter = new ChatFilter(this);
        moderationService = new ModerationService(configManager, databaseManager, schedulerUtil, discordService, auditService, chatFilter, messages);
        containerProtectionService = new ContainerProtectionService(this, configManager, moderationService, auditService, messages);
        locationRepository = new net.yinix.network.teleport.LocationRepository(databaseManager, configManager, getLogger());
        joinTeleportService = new JoinTeleportService(this, configManager, schedulerUtil, messages, locationRepository);
        survivalLocationListener = new net.yinix.network.teleport.SurvivalLocationListener(this, databaseManager, schedulerUtil, configManager);
        net.yinix.network.teleport.TeleportEffects teleportEffects = new net.yinix.network.teleport.TeleportEffects(this, configManager);
        lobbyCommandService = new net.yinix.network.teleport.LobbyCommandService(databaseManager, schedulerUtil, messages, configManager, locationRepository, getLogger(), survivalLocationListener, this, teleportEffects);
        networkTeleportService = new net.yinix.network.teleport.NetworkTeleportService(this, databaseManager, schedulerUtil, messages, configManager, survivalLocationListener, locationRepository, teleportEffects);

        crossChatService.setModerationHooks(moderationService, chatFilter, linkingService);
        yunaService.setModerationHooks(moderationService, chatFilter, linkingService);

        var pm = Bukkit.getPluginManager();
        pm.registerEvents(crossChatService, this);
        pm.registerEvents(altDetectionService, this);
        pm.registerEvents(moderationService, this);
        pm.registerEvents(containerProtectionService, this);
        pm.registerEvents(yunaService, this);
        pm.registerEvents(joinTeleportService, this);
        pm.registerEvents(survivalLocationListener, this);
        pm.registerEvents(lobbyCommandService, this);
        survivalLocationListener.start();

        bindCmd("yinix", this);
        bindCmd("link", linkingService);
        bindCmd("unlink", linkingService);
        bindCmd("alts", altDetectionService);
        bindCmd("warn", moderationService);
        bindCmd("mute", moderationService);
        bindCmd("unmute", moderationService);
        bindCmd("banreview", moderationService);
        bindCmd("chest", containerProtectionService);
        bindCmd("setlobby", lobbyCommandService);
        bindCmd("lobby", lobbyCommandService);
        bindCmd("survival", networkTeleportService);
        bindCmd("pvp", networkTeleportService);

        Bukkit.getAsyncScheduler().runAtFixedRate(this, task -> crossChatService.flushOutbound(), 1, 1, TimeUnit.SECONDS);

        schedulerUtil.runAsync(() -> {
            discordService.startAsync(configManager);
            JDA jda = discordService.getJda();
            if (jda != null) {
                announcementService.registerDiscord(jda);
                crossChatService.registerDiscord(jda);
                linkingService.registerDiscord(jda);
                moderationService.registerDiscord(jda);
                yunaService.registerDiscord(jda);
                new DiscordConfigCommand(configManager, schedulerUtil, messages).registerDiscord(jda);
                discordCommands = new DiscordCommandRegistry(configManager, messages);
                discordCommands.register(jda);
            }
        });
        getLogger().info("YINIXNetwork " + getPluginMeta().getVersion() + " enabled.");
    }

    private void bindCmd(String name, CommandExecutor executor) {
        var cmd = getCommand(name);
        if (cmd != null) {
            cmd.setExecutor(executor);
            if (executor instanceof org.bukkit.command.TabCompleter completer) cmd.setTabCompleter(completer);
            String descriptionKey = "commands." + name + ".description";
            String usageKey = "commands." + name + ".usage";
            if (messages.keys(false).contains(descriptionKey)) cmd.setDescription(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(messages.minecraftBody(descriptionKey, Map.of())));
            if (messages.keys(false).contains(usageKey)) cmd.setUsage(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(messages.minecraftBody(usageKey, Map.of())));
        }
    }

    @Override
    public void onDisable() {
        Bukkit.getAsyncScheduler().cancelTasks(this);
        Bukkit.getGlobalRegionScheduler().cancelTasks(this);
        if (survivalLocationListener != null) {
            survivalLocationListener.stop();
            survivalLocationListener.flushOnDisable();
        }
        if (locationRepository != null) locationRepository.close();
        if (crossChatService != null) crossChatService.shutdown();
        if (messages != null) messages.shutdown();
        if (discordService != null) discordService.shutdown();
        if (databaseManager != null) databaseManager.close();
        getLogger().info("YINIXNetwork disabled cleanly.");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("yinix.admin")) {
            sender.sendMessage(messages.minecraft("common.no-permission", Map.of()));
            return true;
        }
        if (args.length == 0 || "status".equalsIgnoreCase(args[0])) {
            String version = getPluginMeta().getVersion();
            schedulerUtil.runAsync(() -> {
                boolean dbOk = databaseManager != null && databaseManager.isHealthy();
                String dialect = databaseManager != null ? databaseManager.getDialect() : "none";
                String jdaStatus = discordService != null ? discordService.getStatus() : "unknown";
                Runnable reply = () -> {
                    sender.sendMessage(messages.minecraft("yinix.version", Map.of("version", version)));
                    sender.sendMessage(messages.minecraft("yinix.database", Map.of("dialect", dialect, "status", dbOk ? "OK" : "DOWN")));
                    sender.sendMessage(messages.minecraft("yinix.discord", Map.of("status", jdaStatus)));
                };
                if (sender instanceof org.bukkit.entity.Player player) schedulerUtil.runEntity(player, reply, null);
                else schedulerUtil.runGlobal(reply);
            });
            return true;
        }
        if ("preview".equalsIgnoreCase(args[0])) {
            if (args.length < 2) {
                sender.sendMessage(messages.minecraft("yinix.preview-usage", Map.of()));
                return true;
            }
            String key = args[1];
            Map<String, String> samples = sampleMessageValues();
            if (key.startsWith("discord:")) {
                String discordKey = key.substring("discord:".length());
                if (!messages.keys(true).contains(discordKey)) {
                    sender.sendMessage(messages.minecraft("yinix-preview-not-found", Map.of("key", key)));
                } else {
                    sender.sendMessage(messages.minecraft("common.discord-preview", Map.of("key", discordKey, "text", messages.discord(discordKey, samples))));
                }
            } else {
                sender.sendMessage(messages.minecraft("common.preview-header", Map.of("key", key)));
                if (!messages.keys(false).contains(key)) sender.sendMessage(messages.minecraft("yinix-preview-not-found", Map.of("key", key)));
                else sender.sendMessage(messages.minecraft(key, samples));
            }
            return true;
        }
        if ("debugmsg".equalsIgnoreCase(args[0])) {
            if (args.length < 2) {
                sender.sendMessage(messages.minecraft("yinix.preview-usage", Map.of()));
                return true;
            }
            String key = args[1];
            if (!messages.keys(false).contains(key)) {
                sender.sendMessage(messages.minecraft("yinix-preview-not-found", Map.of("key", key)));
                return true;
            }
            Map<String, String> samples = sampleMessageValues();
            String raw = messages.rawMinecraft(key);
            String names = String.join(", ", messages.placeholderNames(raw));
            String rendered = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(messages.renderMinecraftForTest(key, samples));
            sender.sendMessage(messages.minecraft("common.debugmsg-header", Map.of("key", key)));
            sender.sendMessage(messages.minecraft("common.debugmsg-raw", Map.of("raw", raw)));
            sender.sendMessage(messages.minecraft("common.debugmsg-placeholders", Map.of("names", names)));
            sender.sendMessage(messages.minecraft("common.debugmsg-rendered", Map.of("rendered", rendered)));
            return true;
        }
        if ("reload".equalsIgnoreCase(args[0])) {
            sender.sendMessage(messages.minecraft("yinix.reload-started", Map.of()));
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                configManager.reload();
                chatFilter.reload();
                announcementService.reloadTemplates();
                yunaService.reloadProvider();
                yunaService.reloadKnowledge();
                yunaService.reloadPersona();
                messages.reloadAsync().join();
                survivalLocationListener.start();
                discordService.updateActivity(configManager.getDiscordActivity());
                if (discordCommands != null) discordCommands.refresh();
            }).whenComplete((ignored, error) -> {
                var response = error == null
                        ? messages.minecraft("yinix.reload-done", Map.of())
                        : messages.minecraft("common.generic-error", Map.of());
                if (sender instanceof org.bukkit.entity.Player player) schedulerUtil.runEntity(player, () -> player.sendMessage(response), null);
                else schedulerUtil.runGlobal(() -> sender.sendMessage(response));
            });
            return true;
        }
        sender.sendMessage(messages.minecraft("yinix.usage", Map.of()));
        return true;
    }

    @Override
    public java.util.List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("yinix.admin")) return java.util.List.of();
        if (args.length == 1) {
            return java.util.List.of("status", "reload", "preview", "debugmsg").stream()
                    .filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        }
        if (args.length == 2 && ("preview".equalsIgnoreCase(args[0]) || "debugmsg".equalsIgnoreCase(args[0]))) {
            String prefix = args[1].toLowerCase();
            java.util.List<String> keys = new java.util.ArrayList<>(messages.keys(false));
            if ("preview".equalsIgnoreCase(args[0])) {
                for (String dk : messages.keys(true)) keys.add("discord:" + dk);
            }
            return keys.stream().filter(k -> k.toLowerCase().startsWith(prefix)).limit(30).toList();
        }
        return java.util.List.of();
    }

    private Map<String, String> sampleMessageValues() {
        return Map.ofEntries(
                Map.entry("player", "SamplePlayer"), Map.entry("player1", "SampleOne"),
                Map.entry("player2", "SampleTwo"), Map.entry("players", "SampleOne, SampleTwo"),
                Map.entry("discord", "ExampleDiscord#0001"),
                Map.entry("code", "A1B2C3"), Map.entry("duration", "10 minutes"),
                Map.entry("count", "2"), Map.entry("reason", "Sample reason"),
                Map.entry("rule", "Sample server rule"), Map.entry("evidence", "Sample flagged text"),
                Map.entry("end_time", "2026-12-18 12:00 UTC"), Map.entry("created", "2026-12-18 12:00 UTC"),
                Map.entry("revoked_at", "2026-12-18 12:30 UTC"), Map.entry("revoker", "SampleStaff"),
                Map.entry("revoke_reason", "Sample revoke reason"), Map.entry("mute", "yes"),
                Map.entry("next", "1 hour mute"), Map.entry("days", "60"),
                Map.entry("expiry", "2027-02-16 12:00 UTC"), Map.entry("id", "42"),
                Map.entry("uuid", "00000000-0000-0000-0000-000000000000"), Map.entry("mode", "Survival"),
                Map.entry("message", "Sample message"), Map.entry("owner", "SampleOwner"),
                Map.entry("status", "OK"), Map.entry("dialect", "sqlite"),
                Map.entry("version", getPluginMeta().getVersion()), Map.entry("key", "survival-chat"),
                Map.entry("text", "Sample text"), Map.entry("raw", "Sample raw"),
                Map.entry("names", "player"), Map.entry("rendered", "Sample rendered"),
                Map.entry("channel", "#sample"), Map.entry("channel_id", "1234567890"),
                Map.entry("timestamp", "1797595200"), Map.entry("category", "UPDATE"),
                Map.entry("title", "Sample title"), Map.entry("author", "SampleStaff"),
                Map.entry("result", "APPROVED"), Map.entry("actor", "SampleAdmin"),
                Map.entry("matches", "SampleAltOne\n• SampleAltTwo"), Map.entry("action", "joined"),
                Map.entry("reply", "Sample Yuna reply"), Map.entry("seconds", "12"),
                Map.entry("filled", "▰▰▰"), Map.entry("empty", "▱▱▱▱▱▱▱"),
                Map.entry("destination", "lobby"), Map.entry("note", ""),
                Map.entry("online", "12"), Map.entry("max", "100"),
                Map.entry("lobby", "2"), Map.entry("survival", "8"), Map.entry("duels", "2"),
                Map.entry("error", "Sample error")
        );
    }
}
