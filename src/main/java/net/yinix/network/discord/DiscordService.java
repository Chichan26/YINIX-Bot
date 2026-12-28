package net.yinix.network.discord;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.yinix.network.config.ConfigManager;

import java.time.Duration;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages the embedded JDA ("YINIX Network") lifecycle with non-blocking startup and clean shutdown.
 */
public final class DiscordService {
    private final Logger logger;
    private volatile JDA jda;
    private volatile String statusMessage = "Not started";

    public DiscordService(Logger logger) {
        this.logger = logger;
    }

    public void startAsync(ConfigManager config) {
        if (!config.isDiscordEnabled()) {
            statusMessage = "Disabled in config";
            logger.info("Discord module is disabled in config.yml.");
            return;
        }
        String token = config.getDiscordToken();
        if (token == null || token.isBlank()) {
            statusMessage = "Missing token (offline)";
            logger.warning("Discord token not configured (set YINIX_DISCORD_TOKEN or secrets.yml). Running without Discord.");
            return;
        }
        try {
            statusMessage = "Connecting...";
            this.jda = JDABuilder.createDefault(token)
                    .enableIntents(GatewayIntent.GUILD_MESSAGES, GatewayIntent.MESSAGE_CONTENT)
                    .setActivity(Activity.playing(config.getDiscordActivity()))
                    .build();
            this.jda.awaitReady();
            statusMessage = "Connected";
            logger.info("JDA ready for YINIX Network.");
        } catch (Exception e) {
            statusMessage = "Error: " + e.getMessage();
            logger.log(Level.SEVERE, "Failed to start JDA; server will continue without Discord.", e);
        }
    }

    public String getStatus() {
        JDA current = this.jda;
        if (current != null) {
            return current.getStatus().name();
        }
        return statusMessage;
    }

    public JDA getJda() {
        return jda;
    }

    public void updateActivity(String activity) {
        JDA current = this.jda;
        if (current != null && activity != null && !activity.isBlank()) {
            current.getPresence().setActivity(Activity.playing(activity));
        }
    }

    public void shutdown() {
        JDA current = this.jda;
        if (current == null) {
            return;
        }
        try {
            current.shutdown();
            if (!current.awaitShutdown(Duration.ofSeconds(5))) {
                current.shutdownNow();
            }
            logger.info("JDA shut down cleanly.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            current.shutdownNow();
        } catch (Exception e) {
            logger.log(Level.WARNING, "Error during JDA shutdown", e);
        } finally {
            this.jda = null;
        }
    }
}
