package net.yinix.network.discord;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.messages.MessageCatalog;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.awt.Color;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Discord /config and /status slash commands.
 */
public final class DiscordConfigCommand extends ListenerAdapter {
    private final ConfigManager config;
    private final SchedulerUtil scheduler;
    private final MessageCatalog messages;

    public DiscordConfigCommand(ConfigManager config, SchedulerUtil scheduler, MessageCatalog messages) {
        this.config = config;
        this.scheduler = scheduler;
        this.messages = messages;
    }

    public void registerDiscord(JDA jda) {
        if (jda == null) return;
        jda.addEventListener(this);
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if ("status".equals(event.getName())) {
            handleStatus(event);
            return;
        }
        if (!"config".equals(event.getName())) return;
        if (event.getMember() == null || !event.getMember().hasPermission(Permission.ADMINISTRATOR)) {
            event.reply(messages.discord("config.no-permission", Map.of())).setEphemeral(true).queue();
            return;
        }
        String key = event.getOption("setting").getAsString();
        var channel = event.getOption("channel").getAsChannel();
        config.setChannelId(key, channel.getId());
        event.reply(messages.discord("config.set", Map.of("key", key, "channel", channel.getId(), "channel_id", channel.getId())))
                .setEphemeral(true).queue();
    }

    private void handleStatus(SlashCommandInteractionEvent event) {
        List<Player> online = new ArrayList<>(Bukkit.getOnlinePlayers());
        int total = online.size();
        int max = Bukkit.getMaxPlayers();
        if (total == 0) {
            event.replyEmbeds(buildStatusEmbed(0, max, 0, 0, 0)).setEphemeral(true).queue();
            return;
        }
        event.deferReply(true).queue(hook -> {
            AtomicInteger remaining = new AtomicInteger(total);
            AtomicInteger survival = new AtomicInteger();
            AtomicInteger duels = new AtomicInteger();
            AtomicInteger lobby = new AtomicInteger();
            String lobbyWorld = config.getString("worlds.lobby", "lobby");
            List<String> survivalWorlds = config.getSurvivalWorlds();
            List<String> duelsWorlds = config.getDuelsWorlds();

            Runnable finishCheck = () -> {
                if (remaining.decrementAndGet() == 0) {
                    hook.sendMessageEmbeds(buildStatusEmbed(total, max, lobby.get(), survival.get(), duels.get())).queue(null, err -> {});
                }
            };
            for (Player p : online) {
                scheduler.runEntity(p, () -> {
                    if (p.isOnline() && p.getWorld() != null) {
                        String w = p.getWorld().getName();
                        if (survivalWorlds.contains(w)) survival.incrementAndGet();
                        else if (duelsWorlds.contains(w)) duels.incrementAndGet();
                        else if (lobbyWorld.equals(w)) lobby.incrementAndGet();
                    }
                    finishCheck.run();
                }, finishCheck);
            }
        });
    }

    private net.dv8tion.jda.api.entities.MessageEmbed buildStatusEmbed(int online, int max, int lobby, int survival, int duels) {
        return new EmbedBuilder()
                .setTitle(messages.discord("status.embed-title", Map.of()))
                .setColor(new Color(config.getColor("discord.cross-chat.colors.general", 0x7C4DFF)))
                .setDescription(messages.discord("status.embed-body", Map.of(
                        "online", Integer.toString(online),
                        "max", Integer.toString(max),
                        "lobby", Integer.toString(lobby),
                        "survival", Integer.toString(survival),
                        "duels", Integer.toString(duels))))
                .setTimestamp(Instant.now())
                .build();
    }
}
