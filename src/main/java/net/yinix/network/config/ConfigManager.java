package net.yinix.network.config;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.util.List;
import java.io.InputStream;
import java.time.ZoneId;
import java.time.DateTimeException;

/**
 * Loads config.yml and secrets.yml (with environment variable overrides for all secrets).
 */
public final class ConfigManager {
    private final Plugin plugin;
    private FileConfiguration config;
    private FileConfiguration secrets;

    public ConfigManager(Plugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        plugin.saveDefaultConfig();
        plugin.reloadConfig();
        this.config = plugin.getConfig();
        try (InputStream in = plugin.getResource("config.yml")) {
            if (in != null) {
                FileConfiguration defaults = YamlConfiguration.loadConfiguration(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
                for (String path : defaults.getKeys(true)) {
                    if (!defaults.isConfigurationSection(path) && !config.contains(path)) config.set(path, defaults.get(path));
                }
                plugin.saveConfig();
            }
        } catch (Exception ignored) { }

        File secretsExample = new File(plugin.getDataFolder(), "secrets.example.yml");
        if (!secretsExample.exists()) {
            plugin.saveResource("secrets.example.yml", false);
        }
        File secretsFile = new File(plugin.getDataFolder(), "secrets.yml");
        this.secrets = secretsFile.exists()
                ? YamlConfiguration.loadConfiguration(secretsFile)
                : new YamlConfiguration();
    }

    public String getDatabaseType() {
        return config.getString("database.type", "sqlite").toLowerCase();
    }

    public String getSqliteFile() {
        return config.getString("database.sqlite.file", "yinix.db");
    }

    public String getMariaHost() { return config.getString("database.mariadb.host", "localhost"); }
    public int getMariaPort() { return config.getInt("database.mariadb.port", 3306); }
    public String getMariaDatabase() { return config.getString("database.mariadb.database", "yinix"); }
    public String getMariaUsername() { return config.getString("database.mariadb.username", "yinix"); }
    public int getMariaPoolSize() { return config.getInt("database.mariadb.pool-size", 8); }

    public String getMariaPassword() {
        return secretOrEnv("YINIX_DB_PASSWORD", "db-password",
                config.getString("database.mariadb.password", ""));
    }

    public boolean isDiscordEnabled() { return config.getBoolean("discord.enabled", true); }
    public String getDiscordGuildId() { return config.getString("discord.guild-id", ""); }
    public String getDiscordActivity() { return config.getString("discord.activity", "YINIX Network"); }
    public String getChannelId(String key) { return config.getString("discord.channels." + key, ""); }

    public long getWarningExpiryDays() { return Math.max(1, config.getLong("moderation.warning-expiry-days", 60)); }
    public boolean manualWarningAppliesLadderMute() { return config.getBoolean("moderation.manual-warning-applies-ladder-mute", false); }
    public int getBanReviewThreshold() { return Math.max(1, config.getInt("moderation.ban-review-threshold", 4)); }
    public ZoneId getWarningTimeZone() {
        String configured = config.getString("moderation.time-zone", "server");
        if (configured == null || configured.isBlank() || configured.equalsIgnoreCase("server")) return ZoneId.systemDefault();
        try { return ZoneId.of(configured); }
        catch (DateTimeException error) {
            plugin.getLogger().warning("Invalid moderation.time-zone; using the server time zone.");
            return ZoneId.systemDefault();
        }
    }
    public long getMuteDurationSeconds(int offense) {
        return config.getLong("moderation.mute-durations." + switch (offense) {
            case 1 -> "first-seconds"; case 2 -> "second-seconds"; default -> "third-seconds";
        }, switch (offense) { case 1 -> 600L; case 2 -> 3600L; default -> 86400L; });
    }
    public String getText(String path, String fallback) { return config.getString(path, fallback); }
    public String getString(String path, String fallback) { return config.getString(path, fallback); }
    public boolean getBoolean(String path, boolean fallback) { return config.getBoolean(path, fallback); }
    public long getLong(String path, long fallback) { return config.getLong(path, fallback); }
    public double getDouble(String path, double def) { return config.getDouble(path, def); }
    public int getColor(String path, int fallback) { return config.getInt(path, fallback); }

    public void setChannelId(String key, String channelId) {
        config.set("discord.channels." + key, channelId);
        plugin.saveConfig();
    }

    public String getDiscordToken() {
        return secretOrEnv("YINIX_DISCORD_TOKEN", "discord-token", "");
    }

    public String getIpHmacKey() {
        return secretOrEnv("YINIX_IP_HMAC_KEY", "ip-hmac-key", "");
    }

    public String getAiApiKey() {
        return secretOrEnv("YINIX_AI_API_KEY", "ai-api-key", "");
    }

    public List<String> getSurvivalWorlds() { return config.getStringList("worlds.survival"); }
    public List<String> getDuelsWorlds() { return config.getStringList("worlds.duels"); }

    private String secretOrEnv(String envVar, String yamlKey, String fallback) {
        String env = System.getenv(envVar);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String val = secrets.getString(yamlKey, "");
        return (val != null && !val.isBlank()) ? val.trim() : fallback;
    }
}
