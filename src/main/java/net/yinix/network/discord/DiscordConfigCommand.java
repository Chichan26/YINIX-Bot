package net.yinix.network.discord;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.messages.MessageCatalog;
import java.util.Map;

/**
 * Discord /config slash command for setting YINIX channel IDs directly from Discord.
 */
public final class DiscordConfigCommand extends ListenerAdapter {
    private final ConfigManager config;
    private final MessageCatalog messages;

    public DiscordConfigCommand(ConfigManager config, MessageCatalog messages) {
        this.config = config;
        this.messages = messages;
    }

    public void registerDiscord(JDA jda) {
        if (jda == null) return;
        jda.addEventListener(this);
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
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
}
