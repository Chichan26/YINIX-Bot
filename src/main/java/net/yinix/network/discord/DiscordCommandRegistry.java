package net.yinix.network.discord;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.messages.MessageCatalog;

import java.util.List;
import java.util.Map;

/** Registers Discord command descriptions from discord-messages.yml. */
public final class DiscordCommandRegistry {
    private final ConfigManager config;
    private final MessageCatalog messages;
    private volatile JDA jda;

    public DiscordCommandRegistry(ConfigManager config, MessageCatalog messages) {
        this.config = config;
        this.messages = messages;
    }

    public void register(JDA jda) {
        this.jda = jda;
        refresh();
    }

    public void refresh() {
        JDA current = jda;
        if (current == null) return;
        OptionData announceCategory = new OptionData(OptionType.STRING, "category", messages.discord("commands.announce-category-option", Map.of()), true);
        addChoice(announceCategory, "category-maintenance", "MAINTENANCE");
        addChoice(announceCategory, "category-downtime", "DOWNTIME");
        addChoice(announceCategory, "category-event", "EVENT");
        addChoice(announceCategory, "category-update", "UPDATE");
        addChoice(announceCategory, "category-changelog", "CHANGELOG");
        addChoice(announceCategory, "category-giveaway", "GIVEAWAY");
        addChoice(announceCategory, "category-staff", "STAFF_RECRUITMENT");
        addChoice(announceCategory, "category-sponsor", "SPONSOR");

        OptionData configSetting = new OptionData(OptionType.STRING, "setting", messages.discord("commands.config-setting-option", Map.of()), true);
        addChoice(configSetting, "config-choice-link-account", "link-account");
        addChoice(configSetting, "config-choice-survival-chat", "survival-chat");
        addChoice(configSetting, "config-choice-duels-chat", "duels-chat");
        addChoice(configSetting, "config-choice-announcements", "announcements");
        addChoice(configSetting, "config-choice-ban-review", "ban-review");
        addChoice(configSetting, "config-choice-alt-alerts", "alt-alerts");
        addChoice(configSetting, "config-choice-admin-log", "admin-log");

        var commands = List.of(
                Commands.slash("announce", messages.discord("commands.announce-description", Map.of()))
                        .setDefaultPermissions(DefaultMemberPermissions.enabledFor(Permission.MANAGE_SERVER))
                        .addSubcommands(
                                new SubcommandData("create", messages.discord("commands.announce-create-description", Map.of()))
                                        .addOptions(announceCategory),
                                new SubcommandData("list", messages.discord("commands.announce-list-description", Map.of())),
                                new SubcommandData("cancel", messages.discord("commands.announce-cancel-description", Map.of()))
                                        .addOption(OptionType.INTEGER, "id", messages.discord("commands.announce-cancel-id-option", Map.of()), true)
                        ),
                Commands.slash("link", messages.discord("commands.link-description", Map.of()))
                        .addOption(OptionType.STRING, "code", messages.discord("commands.link-code-option", Map.of()), true),
                Commands.slash("config", messages.discord("commands.config-description", Map.of()))
                        .setDefaultPermissions(DefaultMemberPermissions.enabledFor(Permission.ADMINISTRATOR))
                        .addOptions(configSetting)
                        .addOption(OptionType.CHANNEL, "channel", messages.discord("commands.config-channel-option", Map.of()), true),
                Commands.slash("status", messages.discord("commands.status-description", Map.of()))
        );
        String configuredGuild = config.getDiscordGuildId();
        if (configuredGuild != null && !configuredGuild.isBlank()) {
            var guild = current.getGuildById(configuredGuild.trim());
            if (guild != null) {
                guild.updateCommands().addCommands(commands).queue();
                return;
            }
        }
        for (var guild : current.getGuilds()) guild.updateCommands().addCommands(commands).queue();
    }

    private void addChoice(OptionData option, String labelKey, String value) {
        option.addChoice(messages.discord("commands." + labelKey, Map.of()), value);
    }
}
