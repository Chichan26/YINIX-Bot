package net.yinix.network.messages;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reloadable, safe catalogs for all player-facing Minecraft and Discord text. */
public final class MessageCatalog {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-zA-Z0-9_]+)}");
    private static final Pattern TAG = Pattern.compile("<[^>]*>");
    private static final Pattern ANGLE_PLACEHOLDER = Pattern.compile("<([a-zA-Z][a-zA-Z0-9_-]*)>");
    private static final Pattern PAREN_PLACEHOLDER = Pattern.compile("\\(([a-zA-Z][a-zA-Z0-9_]*)\\)");
    private static final Set<String> MINIMESSAGE_SIMPLE_TAGS = Set.of("red", "green", "blue", "yellow", "gold", "aqua", "gray", "grey", "white", "black", "dark_red", "dark_green", "dark_blue", "dark_aqua", "dark_purple", "dark_gray", "light_purple", "bold", "italic", "underlined", "strikethrough", "obfuscated", "reset", "newline", "br", "b", "i", "u", "st", "obf", "click", "hover", "insertion", "key", "lang", "translate", "selector", "score", "objective", "content", "nbt", "translatable", "font", "gradient", "rainbow", "transition", "color", "colour");
    private static final Pattern TAG_OR_PLACEHOLDER = Pattern.compile("(<[^>]*>|\\{[a-zA-Z0-9_]+})");
    private static final Pattern UNPARSED_TAG = Pattern.compile("<\\/?[A-Za-z][^>]*>|<[A-Za-z][^>]*$");
    private static final Map<String, Set<String>> REQUIRED = Map.ofEntries(
            Map.entry("link.request-player", Set.of("discord")),
            Map.entry("link.success", Set.of("discord")),
            Map.entry("link.unlinked", Set.of("player")),
            Map.entry("alts.allow-success", Set.of("player1", "player2")),
            Map.entry("alts.remove-success", Set.of("player1", "player2")),
            Map.entry("alts.check-none", Set.of("player")),
            Map.entry("alts.check-found", Set.of("player", "matches")),
            Map.entry("container.info", Set.of("owner", "mode")),
            Map.entry("container.trusted-list", Set.of("players")),
            Map.entry("container.trust-success", Set.of("player")),
            Map.entry("container.untrust-success", Set.of("player")),
            Map.entry("moderation.warning", Set.of("count", "reason", "rule", "evidence", "duration", "end_time", "next", "expiry")),
            Map.entry("moderation.review-title", Set.of("id", "player")),
            Map.entry("crosschat.discord-in", Set.of("mode", "player", "message")),
            Map.entry("crosschat.player-chat", Set.of("mode", "player", "message")),
            Map.entry("yuna.cooldown", Set.of("seconds")),
            Map.entry("yinix.version", Set.of("version")),
            Map.entry("yinix.database", Set.of("dialect", "status")),
            Map.entry("yinix.discord", Set.of("status")),
            Map.entry("common.preview-header", Set.of("key")),
            Map.entry("link.code-ready", Set.of("code")),
            Map.entry("announcement.ingame", Set.of("title")),
            Map.entry("yuna.prefix", Set.of("reply"))
    );
    private static final Map<String, Set<String>> DISCORD_REQUIRED = Map.ofEntries(
            Map.entry("link.player-offline", Set.of("player")),
            Map.entry("link.request-sent", Set.of("player")),
            Map.entry("link.use-channel", Set.of("channel")),
            Map.entry("config.set", Set.of("key", "channel", "channel_id")),
            Map.entry("status.embed-body", Set.of("online", "max", "lobby", "survival", "duels")),
            Map.entry("announcement.modal-title", Set.of("category")),
            Map.entry("announcement.scheduled", Set.of("timestamp")),
            Map.entry("announcement.embed-title", Set.of("category", "title")),
            Map.entry("announcement.embed-footer", Set.of("author")),
            Map.entry("moderation.review-title", Set.of("id", "player")),
            Map.entry("moderation.review-body", Set.of("uuid", "evidence")),
            Map.entry("moderation.review-decided", Set.of("id", "result", "actor")),
            Map.entry("moderation.save-failed", Set.of("category")),
            Map.entry("crosschat.chat", Set.of("mode", "player", "message")),
            Map.entry("crosschat.fallback", Set.of("player", "message")),
            Map.entry("crosschat.presence", Set.of("player", "action")),
            Map.entry("alts.embed-body", Set.of("player", "uuid", "matches")),
            Map.entry("yuna.cooldown", Set.of("seconds"))
    );
    private final Set<String> lengthWarnings = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final Map<String, String> SMALL_CAPS = smallCapsMap();

    private final Plugin plugin;
    private final CatalogSnapshot defaultMinecraft;
    private final CatalogSnapshot defaultDiscord;
    private final boolean minecraftFilePresentAtStartup;
    private final boolean discordFilePresentAtStartup;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "YINIX-Message-Reload");
        thread.setDaemon(true);
        return thread;
    });
    private volatile CatalogSnapshot minecraft;
    private volatile CatalogSnapshot discord;
    private int repairedTokenCount;
    private final List<String> repairedFiles = new ArrayList<>();

    public MessageCatalog(Plugin plugin) {
        this.plugin = plugin;
        this.minecraftFilePresentAtStartup = new File(plugin.getDataFolder(), "messages.yml").isFile();
        this.discordFilePresentAtStartup = new File(plugin.getDataFolder(), "discord-messages.yml").isFile();
        this.defaultMinecraft = loadDefaults("messages.yml", "messages");
        this.defaultDiscord = loadDefaults("discord-messages.yml", "discord");
        this.minecraft = defaultMinecraft;
        this.discord = defaultDiscord;
        loadStartup();
    }

    public CompletableFuture<Void> reloadAsync() {
        return CompletableFuture.runAsync(this::loadFiles, io);
    }

    public Component minecraft(String key, Map<String, String> values) {
        CatalogSnapshot snapshot = minecraft;
        String template = resolve(snapshot, key, REQUIRED, true);
        template = validateRuntimeTemplate(key, template, defaultMinecraft.values().getOrDefault("messages." + key, template), values, true);
        template = applySmallCapsIfEnabled(snapshot, key, template);
        List<Component> parts = new ArrayList<>();
        String prefix = snapshot.values().getOrDefault("prefix", "<gradient:#B388FF:#7C4DFF>[YINIX]</gradient> ");
        parts.add(parseMinecraft(prefix, "prefix", Map.of()));
        parts.add(parseMinecraft(template, key, values));
        return Component.empty().children(parts);
    }

    public Component minecraftBody(String key, Map<String, String> values) {
        CatalogSnapshot snapshot = minecraft;
        String template = resolve(snapshot, key, REQUIRED, true);
        template = validateRuntimeTemplate(key, template, defaultMinecraft.values().getOrDefault("messages." + key, template), values, true);
        template = applySmallCapsIfEnabled(snapshot, key, template);
        return parseMinecraft(template, key, values);
    }

    public String discord(String key, Map<String, String> values) {
        String template = resolve(discord, key, DISCORD_REQUIRED, false);
        template = validateRuntimeTemplate(key, template, defaultDiscord.values().getOrDefault("discord." + key, template), values, false);
        String rendered = substituteLiteral(template, values);
        int limit = discordLimit(key);
        if (rendered.length() > limit) {
            if (lengthWarnings.add(key)) plugin.getLogger().warning("Rendered Discord message '" + key + "' exceeded " + limit + " characters; truncating it.");
            rendered = rendered.substring(0, limit);
        }
        return rendered;
    }

    public String rawMinecraft(String key) { return resolve(minecraft, key, REQUIRED, true); }
    public String rawDiscord(String key) { return resolve(discord, key, DISCORD_REQUIRED, false); }

    public List<String> keys(boolean discordCatalog) {
        CatalogSnapshot snapshot = discordCatalog ? discord : minecraft;
        String root = discordCatalog ? "discord." : "messages.";
        return snapshot.values().keySet().stream().filter(k -> k.startsWith(root) && !k.endsWith(".style"))
                .map(k -> k.substring(root.length())).sorted().toList();
    }

    public void shutdown() { io.shutdownNow(); }

    private void loadStartup() {
        migrateAnnouncementPrefixes();
        migrateLegacyMessages();
        repairLegacyPlaceholderFiles();
        if (repairedTokenCount > 0) {
            plugin.getLogger().info("Repaired " + repairedTokenCount + " legacy message token(s) in " + String.join(", ", repairedFiles) + ".");
        }
        loadFiles();
    }

    private void repairLegacyPlaceholderFiles() {
        Map<String, String> minecraftDefaults = defaultMinecraft.values();
        repairCatalogFile(new File(plugin.getDataFolder(), "messages.yml"), "messages.", minecraftDefaults);

        File configFile = new File(plugin.getDataFolder(), "config.yml");
        if (!configFile.isFile()) return;
        YamlConfiguration config = new YamlConfiguration();
        try { config.loadFromString(Files.readString(configFile.toPath(), StandardCharsets.UTF_8)); }
        catch (Exception error) { plugin.getLogger().warning("Could not inspect config.yml key moderation.messages.warning for legacy placeholders; leaving it unchanged."); return; }
        String legacyWarning = config.getString("moderation.messages.warning");
        if (legacyWarning == null) return;
        Set<String> expected = placeholders(minecraftDefaults.getOrDefault("messages.moderation.warning", ""));
        String repaired = replaceLegacyTokens(legacyWarning, expected);
        if (repaired.equals(legacyWarning)) return;
        File backup = backupBeforeRepair(configFile);
        if (backup == null) { plugin.getLogger().warning("Could not back up config.yml key moderation.messages.warning; leaving it unchanged and using the default warning message."); return; }
        config.set("moderation.messages.warning", repaired);
        try {
            config.save(configFile);
            repairedTokenCount += countRepairedTokens(legacyWarning, repaired, expected);
            repairedFiles.add("config.yml");
            plugin.getLogger().info("Repaired legacy placeholders in config.yml key moderation.messages.warning; backup=" + backup.getName() + ".");
        } catch (IOException error) {
            plugin.getLogger().log(Level.WARNING, "Could not save repaired config.yml warning text; the original and backup were retained.", error);
        }
    }

    private void repairCatalogFile(File file, String root, Map<String, String> defaults) {
        if (!file.isFile()) return;
        YamlConfiguration yaml = new YamlConfiguration();
        try { yaml.loadFromString(Files.readString(file.toPath(), StandardCharsets.UTF_8)); }
        catch (Exception error) { plugin.getLogger().warning("Could not inspect " + file.getName() + " keys (all) for legacy placeholders; leaving it unchanged and using defaults."); return; }
        List<String> changedKeys = new ArrayList<>();
        int repairedInFile = 0;
        for (String key : yaml.getKeys(true)) {
            if (yaml.isConfigurationSection(key) || !key.startsWith(root) || !(yaml.get(key) instanceof String text)) continue;
            String defaultText = defaults.get(key);
            if (defaultText == null) continue;
            String repaired = replaceLegacyTokens(text, placeholders(defaultText));
            if (!repaired.equals(text)) {
                yaml.set(key, repaired);
                changedKeys.add(key.substring(root.length() + 1));
                repairedInFile += countRepairedTokens(text, repaired, placeholders(defaultText));
            }
        }
        if (changedKeys.isEmpty()) return;
        File backup = backupBeforeRepair(file);
        if (backup == null) { plugin.getLogger().warning("Could not back up " + file.getName() + " keys " + String.join(", ", changedKeys) + "; leaving it unchanged and using defaults."); return; }
        try {
            yaml.save(file);
            repairedTokenCount += repairedInFile;
            repairedFiles.add(file.getName());
            plugin.getLogger().info("Repaired legacy placeholders in " + file.getName() + " keys " + String.join(", ", changedKeys) + "; backup=" + backup.getName() + ".");
        } catch (IOException error) {
            plugin.getLogger().log(Level.WARNING, "Could not save repaired " + file.getName() + "; original and backup were retained.", error);
        }
    }

    private File backupBeforeRepair(File file) {
        File backup = new File(new File(plugin.getDataFolder(), "backups"), file.getName().replace(".yml", "-before-placeholder-repair-")
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".yml");
        try {
            Files.createDirectories(backup.toPath().getParent());
            Files.copy(file.toPath(), backup.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
            return backup;
        } catch (IOException error) {
            plugin.getLogger().log(Level.WARNING, "Could not back up " + file.getName() + "; leaving it unchanged.", error);
            return null;
        }
    }

    private static String replaceLegacyTokens(String text, Set<String> expected) {
        return replaceTokenPattern(replaceTokenPattern(text, ANGLE_PLACEHOLDER, expected), PAREN_PLACEHOLDER, expected);
    }

    private static String replaceTokenPattern(String text, Pattern pattern, Set<String> expected) {
        Matcher matcher = pattern.matcher(text);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String name = matcher.group(1);
            String replacement = expected.contains(name) ? "{" + name + "}" : matcher.group();
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static int countRepairedTokens(String before, String after, Set<String> expected) {
        if (before.isEmpty()) return 0;
        int count = 0;
        for (String name : expected) {
            count += countOccurrences(before, "<" + name + ">") + countOccurrences(before, "(" + name + ")");
        }
        return count;
    }

    private static int countOccurrences(String text, String token) {
        int count = 0, at = 0;
        while ((at = text.indexOf(token, at)) >= 0) { count++; at += token.length(); }
        return count;
    }

    public static String migrateLegacyPlaceholdersForTest(String text, Set<String> expected) {
        return replaceLegacyTokens(text, expected);
    }

    private void migrateAnnouncementPrefixes() {
        File oldFile = new File(plugin.getDataFolder(), "templates/announcements.yml");
        File messageFile = new File(plugin.getDataFolder(), "discord-messages.yml");
        if (!oldFile.isFile()) return;
        YamlConfiguration old = new YamlConfiguration();
        try { old.loadFromString(Files.readString(oldFile.toPath(), StandardCharsets.UTF_8)); }
        catch (Exception error) { plugin.getLogger().warning("Could not read legacy announcement templates; leaving the file unchanged."); return; }
        List<String> categories = List.of("MAINTENANCE", "DOWNTIME", "EVENT", "UPDATE", "CHANGELOG", "GIVEAWAY", "STAFF_RECRUITMENT", "SPONSOR");
        if (categories.stream().noneMatch(c -> old.contains("categories." + c + ".title-prefix"))) return;
        File backup = new File(new File(plugin.getDataFolder(), "backups"), "announcement-templates-before-message-migration-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".yml");
        try {
            Files.createDirectories(backup.toPath().getParent());
            Files.copy(oldFile.toPath(), backup.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
            YamlConfiguration discordFileCfg = new YamlConfiguration();
            if (discordFilePresentAtStartup) discordFileCfg.loadFromString(Files.readString(messageFile.toPath(), StandardCharsets.UTF_8));
            else discordFileCfg.loadFromString(readBundled("discord-messages.yml"));
            for (String category : categories) {
                String key = "discord.announcement.prefix-" + category.toLowerCase(java.util.Locale.ROOT);
                String prefix = old.getString("categories." + category + ".title-prefix");
                if (prefix != null && (!discordFilePresentAtStartup || !discordFileCfg.contains(key))) discordFileCfg.set(key, prefix);
                old.set("categories." + category + ".title-prefix", null);
            }
            discordFileCfg.save(messageFile);
            old.save(oldFile);
            plugin.getLogger().info("Migrated announcement title text to discord-messages.yml; backup saved as " + backup.getName() + ".");
        } catch (Exception error) {
            plugin.getLogger().log(Level.WARNING, "Could not complete announcement text migration; the template backup was retained.", error);
        }
    }

    private void loadFiles() {
        minecraft = loadFile("messages.yml", "messages", minecraft, REQUIRED, true);
        discord = loadFile("discord-messages.yml", "discord", discord, DISCORD_REQUIRED, false);
    }

    private CatalogSnapshot loadFile(String filename, String root, CatalogSnapshot lastGood,
                                     Map<String, Set<String>> required, boolean miniMessage) {
        File file = new File(plugin.getDataFolder(), filename);
        if (!file.exists()) {
            try { plugin.saveResource(filename, false); }
            catch (IllegalArgumentException e) {
                plugin.getLogger().warning("Missing bundled " + filename + "; using built-in safe defaults.");
                return lastGood;
            }
        }
        YamlConfiguration loaded = new YamlConfiguration();
        try {
            loaded.loadFromString(Files.readString(file.toPath(), StandardCharsets.UTF_8));
        } catch (IOException | InvalidConfigurationException error) {
            int line = error instanceof org.yaml.snakeyaml.error.MarkedYAMLException marked && marked.getProblemMark() != null
                    ? marked.getProblemMark().getLine() + 1 : -1;
            plugin.getLogger().log(Level.WARNING, "Could not parse " + filename + (line > 0 ? " at line " + line : "") + "; keeping the last good message catalog.");
            return lastGood;
        }

        Map<String, String> candidate = flatten(loaded);
        Map<String, String> defaults = (root.equals("messages") ? defaultMinecraft : defaultDiscord).values();
        boolean changed = false;
        for (Map.Entry<String, String> entry : defaults.entrySet()) {
            if (entry.getKey().startsWith(root + ".") && !candidate.containsKey(entry.getKey())) {
                candidate.put(entry.getKey(), entry.getValue());
                changed = true;
            }
        }
        for (Map.Entry<String, String> entry : defaults.entrySet()) {
            if (!entry.getKey().startsWith(root + ".")) continue;
            String text = candidate.get(entry.getKey());
            if (text != null && !placeholders(text).containsAll(placeholders(entry.getValue()))) {
                plugin.getLogger().warning("Message key '" + entry.getKey().substring(root.length() + 1) + "' in " + filename + " is missing required placeholders; using its default.");
                candidate.put(entry.getKey(), entry.getValue());
            }
            text = candidate.get(entry.getKey());
            if (text != null && !placeholders(entry.getValue()).containsAll(placeholders(text))) {
                plugin.getLogger().warning("Message key '" + entry.getKey().substring(root.length() + 1) + "' in " + filename + " has unknown placeholders; using its default.");
                candidate.put(entry.getKey(), entry.getValue());
            }
        }
        for (Map.Entry<String, Set<String>> entry : required.entrySet()) {
            String fullKey = root + "." + entry.getKey();
            String text = candidate.get(fullKey);
            if (text == null) continue;
            Set<String> found = placeholders(text);
            if (!found.containsAll(entry.getValue())) {
                plugin.getLogger().warning("Message key '" + entry.getKey() + "' in " + filename + " is missing required placeholders; using its default.");
                candidate.put(fullKey, defaults.get(fullKey));
            }
        }
        if (miniMessage) {
            validateMiniMessage("prefix", candidate, defaults);
            for (String fullKey : List.copyOf(candidate.keySet())) {
                if (fullKey.startsWith(root + ".") && !fullKey.startsWith("format.")) validateMiniMessage(fullKey, candidate, defaults);
            }
        } else validateDiscordLengths(root, candidate, defaults);
        if (changed) {
            try { saveMerged(file, root, candidate); }
            catch (IOException e) { plugin.getLogger().log(Level.WARNING, "Could not add new keys to " + filename + "; loaded existing values without overwriting edits.", e); }
        }
        return new CatalogSnapshot(Map.copyOf(candidate));
    }

    private void validateMiniMessage(String fullKey, Map<String, String> candidate, Map<String, String> defaults) {
        String value = candidate.get(fullKey);
        if (value == null) return;
        try {
            Matcher oldStyle = ANGLE_PLACEHOLDER.matcher(value);
            while (oldStyle.find()) {
                String tag = oldStyle.group(1).toLowerCase(java.util.Locale.ROOT);
                if (!MINIMESSAGE_SIMPLE_TAGS.contains(tag)) throw new IllegalArgumentException("Legacy angle-bracket placeholder");
            }
            Component parsed = MiniMessage.miniMessage().deserialize(value);
            if (UNPARSED_TAG.matcher(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(parsed)).find()) {
                throw new IllegalArgumentException("Unparsed formatting tag");
            }
        }
        catch (RuntimeException error) {
            String keyName = fullKey.startsWith("messages.") ? fullKey.substring("messages.".length()) : fullKey;
            plugin.getLogger().warning("Invalid MiniMessage in '" + keyName + "'; using its default.");
            candidate.put(fullKey, defaults.get(fullKey));
        }
    }

    private void validateDiscordLengths(String root, Map<String, String> candidate, Map<String, String> defaults) {
        for (String fullKey : List.copyOf(candidate.keySet())) {
            if (!fullKey.startsWith(root + ".")) continue;
            String key = fullKey.substring(root.length() + 1);
            int limit = discordLimit(key);
            String text = candidate.get(fullKey);
            if (text != null && text.length() > limit) {
                plugin.getLogger().warning("Discord message key '" + key + "' exceeds its " + limit + " character limit; using its default.");
                candidate.put(fullKey, defaults.get(fullKey));
            }
        }
    }

    private static int discordLimit(String key) {
        if (key.contains("modal-title")) return 45;
        if (key.endsWith("-label")) return 45;
        if (key.endsWith("-placeholder")) return 100;
        if (key.startsWith("commands.") && (key.endsWith("-description") || key.endsWith("-option"))) return 100;
        if (key.startsWith("commands.") && key.contains("category-")) return 100;
        if (key.contains("button-")) return 80;
        if (key.endsWith("embed-title") || key.endsWith(".embed-title")) return 256;
        if (key.endsWith("embed-description") || key.endsWith("review-body") || key.endsWith("embed-body")) return 4096;
        if (key.endsWith("embed-footer")) return 2048;
        return 2000;
    }

    private String resolve(CatalogSnapshot snapshot, String key, Map<String, Set<String>> required, boolean miniMessage) {
        String root = miniMessage ? "messages." : "discord.";
        String full = root + key;
        String text = snapshot.values().get(full);
        if (text == null) {
            plugin.getLogger().warning("Missing message key '" + key + "'; using its default.");
            CatalogSnapshot defaults = miniMessage ? defaultMinecraft : defaultDiscord;
            text = defaults.values().getOrDefault(full, key);
        }
        Set<String> expected = required.get(key);
        if (expected != null && !placeholders(text).containsAll(expected)) {
            plugin.getLogger().warning("Message key '" + key + "' is missing required placeholders; using its default.");
            CatalogSnapshot defaults = miniMessage ? defaultMinecraft : defaultDiscord;
            text = defaults.values().getOrDefault(full, text);
        }
        return text;
    }

    private String validateRuntimeTemplate(String key, String template, String defaults, Map<String, String> values, boolean miniMessage) {
        Set<String> allowed = placeholders(defaults);
        Set<String> found = placeholders(template);
        boolean invalid = !allowed.containsAll(found) || !found.containsAll(allowed) || !values.keySet().containsAll(allowed);
        if (miniMessage) {
            Matcher oldStyle = ANGLE_PLACEHOLDER.matcher(template);
            while (oldStyle.find()) {
                String name = oldStyle.group(1);
                if (allowed.contains(name) || !MINIMESSAGE_SIMPLE_TAGS.contains(name.toLowerCase(java.util.Locale.ROOT))) invalid = true;
            }
            Matcher paren = PAREN_PLACEHOLDER.matcher(template);
            while (paren.find()) if (allowed.contains(paren.group(1))) invalid = true;
        }
        if (invalid) {
            plugin.getLogger().warning("Message key '" + key + "' has an unknown, missing, or unresolved placeholder; using its default text.");
            template = defaults;
        }
        if (miniMessage) {
            Matcher unresolved = PLACEHOLDER.matcher(template);
            StringBuffer safe = new StringBuffer();
            while (unresolved.find()) {
                String name = unresolved.group(1);
                String replacement = values.containsKey(name) ? unresolved.group() : "?";
                unresolved.appendReplacement(safe, Matcher.quoteReplacement(replacement));
            }
            unresolved.appendTail(safe);
            return safe.toString();
        }
        String rendered = substituteLiteral(template, values);
        if (PLACEHOLDER.matcher(rendered).find()) {
            plugin.getLogger().warning("Message key '" + key + "' still has an unresolved placeholder after fallback; hiding the token.");
            rendered = PLACEHOLDER.matcher(rendered).replaceAll("?");
        }
        return rendered;
    }

    public static String renderPlaceholdersForTest(String template, Map<String, String> values) {
        return substituteLiteral(template, values);
    }

    public static Set<String> placeholderNames(String template) { return Set.copyOf(placeholders(template)); }

    private Component parseMinecraft(String template, String key, Map<String, String> values) {
        try {
            PreparedTemplate prepared = prepareMinecraftTemplate(template, key, values);
            List<net.kyori.adventure.text.minimessage.tag.resolver.TagResolver> resolvers = new ArrayList<>();
            prepared.values().forEach((name, value) -> resolvers.add(Placeholder.unparsed(name, value == null ? "" : value)));
            return strictParser().deserialize(prepared.template(), resolvers.toArray(net.kyori.adventure.text.minimessage.tag.resolver.TagResolver[]::new));
        } catch (RuntimeException error) {
            plugin.getLogger().warning("Could not render Minecraft message '" + key + "'; using the default.");
            String fallback = defaultMinecraft.values().getOrDefault("prefix", "<gradient:#B388FF:#7C4DFF>[YINIX]</gradient> ");
            if (!"prefix".equals(key)) fallback = defaultMinecraft.values().getOrDefault("messages." + key, "Message unavailable.");
            return MiniMessage.miniMessage().deserialize(fallback);
        }
    }

    private PreparedTemplate prepareMinecraftTemplate(String template, String key, Map<String, String> values) {
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuffer output = new StringBuffer();
        Map<String, String> resolverValues = new LinkedHashMap<>();
        while (matcher.find()) {
            String name = matcher.group(1);
            String before = template.substring(0, matcher.start());
            int tagStart = before.lastIndexOf('<');
            int tagEnd = before.lastIndexOf('>');
            if (tagStart > tagEnd) throw new IllegalArgumentException("Placeholder inside MiniMessage tag attributes");
            if (!values.containsKey(name)) throw new IllegalArgumentException("Missing placeholder " + name);
            String resolverName = "yinix_placeholder_" + name;
            resolverValues.put(resolverName, values.get(name));
            matcher.appendReplacement(output, Matcher.quoteReplacement("<" + resolverName + ">"));
        }
        matcher.appendTail(output);
        return new PreparedTemplate(output.toString(), resolverValues);
    }

    public Component renderMinecraftForTest(String key, Map<String, String> values) {
        return minecraft(key, values);
    }

    public static Component renderMinecraftTemplateForTest(String template, Map<String, String> values) {
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuffer output = new StringBuffer();
        Map<String, String> resolverValues = new LinkedHashMap<>();
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!values.containsKey(name)) throw new IllegalArgumentException("Missing placeholder " + name);
            String before = template.substring(0, matcher.start());
            if (before.lastIndexOf('<') > before.lastIndexOf('>')) throw new IllegalArgumentException("Placeholder inside MiniMessage tag attributes");
            String resolverName = "yinix_placeholder_" + name;
            resolverValues.put(resolverName, values.get(name));
            matcher.appendReplacement(output, Matcher.quoteReplacement("<" + resolverName + ">"));
        }
        matcher.appendTail(output);
        List<net.kyori.adventure.text.minimessage.tag.resolver.TagResolver> resolvers = new ArrayList<>();
        resolverValues.forEach((name, value) -> resolvers.add(Placeholder.unparsed(name, value)));
        return MiniMessage.miniMessage().deserialize(output.toString(), resolvers.toArray(net.kyori.adventure.text.minimessage.tag.resolver.TagResolver[]::new));
    }

    private record PreparedTemplate(String template, Map<String, String> values) {}

    private static MiniMessage strictParser() { return MiniMessage.miniMessage(); }

    private String applySmallCapsIfEnabled(CatalogSnapshot snapshot, String key, String template) {
        if (!Boolean.parseBoolean(snapshot.values().getOrDefault("format.small-caps.enabled", "false"))
                || key.startsWith("commands.") || template.contains("/") || template.contains("http://") || template.contains("https://")) return template;
        String selected = snapshot.values().getOrDefault("format.small-caps.keys", "");
        if (!List.of(selected.split(",")).contains(key)) return template;
        Matcher matcher = TAG_OR_PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        int pos = 0;
        while (matcher.find()) {
            out.append(convertSmallCaps(template.substring(pos, matcher.start()))).append(matcher.group());
            pos = matcher.end();
        }
        return out.append(convertSmallCaps(template.substring(pos))).toString();
    }

    public static String convertSmallCaps(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (char c : value.toCharArray()) out.append(SMALL_CAPS.getOrDefault(String.valueOf(c), String.valueOf(c)));
        return out.toString();
    }

    private static Map<String, String> smallCapsMap() {
        String from = "abcdefghijklmnopqrstuvwxyz";
        String to = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡxʏᴢ";
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < from.length(); i++) out.put(String.valueOf(from.charAt(i)), String.valueOf(to.charAt(i)));
        for (int i = 0; i < from.length(); i++) out.put(String.valueOf(from.charAt(i)).toUpperCase(), String.valueOf(to.charAt(i)));
        return Map.copyOf(out);
    }

    private static String substituteLiteral(String template, Map<String, String> values) {
        String out = template;
        for (Map.Entry<String, String> entry : values.entrySet()) out = out.replace("{" + entry.getKey() + "}", entry.getValue() == null ? "" : entry.getValue());
        return out;
    }

    private static Set<String> placeholders(String text) {
        java.util.HashSet<String> result = new java.util.HashSet<>();
        Matcher matcher = PLACEHOLDER.matcher(text);
        while (matcher.find()) result.add(matcher.group(1));
        return result;
    }

    private void migrateLegacyMessages() {
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        File messagesFile = new File(plugin.getDataFolder(), "messages.yml");
        File discordFile = new File(plugin.getDataFolder(), "discord-messages.yml");
        if (!configFile.isFile()) return;
        YamlConfiguration legacy = new YamlConfiguration();
        try { legacy.loadFromString(Files.readString(configFile.toPath(), StandardCharsets.UTF_8)); }
        catch (Exception e) { plugin.getLogger().warning("Could not migrate legacy message values from config.yml; leaving that file unchanged."); return; }
        boolean oldKeys = legacy.contains("moderation.messages") || legacy.contains("moderation.rule-text")
                || legacy.contains("discord.cross-chat.survival.join-text") || legacy.contains("discord.cross-chat.survival.leave-text")
                || legacy.contains("discord.cross-chat.survival.join-footer") || legacy.contains("discord.cross-chat.survival.leave-footer")
                || legacy.contains("discord.cross-chat.duels.join-text") || legacy.contains("discord.cross-chat.duels.leave-text")
                || legacy.contains("discord.cross-chat.duels.join-footer") || legacy.contains("discord.cross-chat.duels.leave-footer");
        if (!oldKeys) return;

        File backup = new File(new File(plugin.getDataFolder(), "backups"), "config-before-message-migration-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".yml");
        try {
            Files.createDirectories(backup.toPath().getParent());
            Files.copy(configFile.toPath(), backup.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
            YamlConfiguration messageCfg = new YamlConfiguration();
            YamlConfiguration discordCfg = new YamlConfiguration();
            boolean hadMessages = minecraftFilePresentAtStartup;
            boolean hadDiscord = discordFilePresentAtStartup;
            if (messagesFile.exists()) messageCfg.loadFromString(Files.readString(messagesFile.toPath(), StandardCharsets.UTF_8));
            else messageCfg.loadFromString(readBundled("messages.yml"));
            if (discordFile.exists()) discordCfg.loadFromString(Files.readString(discordFile.toPath(), StandardCharsets.UTF_8));
            else discordCfg.loadFromString(readBundled("discord-messages.yml"));
            for (String leaf : List.of("warning", "ban-review", "save-failed-player")) {
                String value = legacy.getString("moderation.messages." + leaf);
                String target = "messages.moderation." + ("ban-review".equals(leaf) ? "ban-review-player" : leaf);
                if ("warning".equals(leaf) && value != null) value = normalizeLegacyWarningPlaceholders(value);
                if (value != null && (!hadMessages || !messageCfg.contains(target))) messageCfg.set(target, value);
            }
            String rule = legacy.getString("moderation.rule-text");
            if (rule != null && (!hadMessages || !messageCfg.contains("messages.moderation.rule"))) messageCfg.set("messages.moderation.rule", rule);
            if (!hadDiscord) {
                for (String mode : List.of("survival", "duels")) for (String action : List.of("join", "leave")) {
                    String text = legacy.getString("discord.cross-chat." + mode + "." + action + "-text");
                    String footer = legacy.getString("discord.cross-chat." + mode + "." + action + "-footer");
                    if (text != null) discordCfg.set("discord.crosschat." + mode + "-" + action, text);
                    if (footer != null) discordCfg.set("discord.crosschat." + mode + "-" + action + "-footer", footer);
                }
            }
            messageCfg.save(messagesFile);
            discordCfg.save(discordFile);
            legacy.set("moderation.messages", null);
            legacy.set("moderation.rule-text", null);
            for (String mode : List.of("survival", "duels")) for (String action : List.of("join", "leave")) {
                legacy.set("discord.cross-chat." + mode + "." + action + "-text", null);
                legacy.set("discord.cross-chat." + mode + "." + action + "-footer", null);
            }
            legacy.save(configFile);
            plugin.getLogger().info("Migrated legacy message settings to messages.yml; backup saved as " + backup.getName() + ".");
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Could not complete message migration; the config backup was retained and the original remains available.", e);
        }
    }

    private static String normalizeLegacyWarningPlaceholders(String template) {
        Set<String> legacyNames = Set.of("reason", "rule", "count", "evidence", "duration", "end_time", "next", "expiry");
        Matcher matcher = ANGLE_PLACEHOLDER.matcher(template);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String replacement = legacyNames.contains(matcher.group(1)) ? "{" + matcher.group(1) + "}" : matcher.group();
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private void saveMerged(File file, String root, Map<String, String> flat) throws IOException {
        YamlConfiguration existing = new YamlConfiguration();
        try { existing.loadFromString(Files.readString(file.toPath(), StandardCharsets.UTF_8)); }
        catch (InvalidConfigurationException e) { return; }
        flat.forEach((path, value) -> { if (!existing.contains(path)) existing.set(path, value); });
        existing.save(file);
    }

    private String readBundled(String name) throws IOException {
        try (var stream = plugin.getResource(name)) {
            if (stream == null) throw new IOException("Missing bundled " + name);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private CatalogSnapshot loadDefaults(String filename, String root) {
        try {
            YamlConfiguration defaults = new YamlConfiguration();
            defaults.loadFromString(readBundled(filename));
            return new CatalogSnapshot(Map.copyOf(flatten(defaults)));
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Cannot load bundled message defaults from " + filename, e);
            return new CatalogSnapshot(Map.of());
        }
    }

    private static Map<String, String> flatten(YamlConfiguration config) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String key : config.getKeys(true)) {
            if (!config.isConfigurationSection(key)) {
                Object value = config.get(key);
                if (value instanceof String text) out.put(key, text);
                else if (value instanceof List<?> list) out.put(key, String.join(",", list.stream().map(String::valueOf).toList()));
            }
        }
        return out;
    }

    private record CatalogSnapshot(Map<String, String> values) {}
}
