package net.yinix.network;

import net.yinix.network.alts.AltDetectionService;
import net.yinix.network.crosschat.CrossChatService;
import net.yinix.network.moderation.ChatFilter;
import net.yinix.network.messages.MessageCatalog;
import net.yinix.network.moderation.ModerationService;
import net.yinix.network.yuna.YunaService;
import net.yinix.network.protection.ContainerProtectionService;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.Map;
import java.util.List;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import java.time.Instant;
import java.time.ZoneId;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipFile;
import org.bukkit.configuration.file.YamlConfiguration;

import static org.junit.jupiter.api.Assertions.*;

class FeatureUnitTests {
    private static final Pattern LEFTOVER_PLACEHOLDER = Pattern.compile("\\{[a-zA-Z0-9_]+}");

    @Test
    void everyBundledMessageRendersWithoutUnknownOrUnfilledPlaceholders() throws Exception {
        Map<String, String> samples = sampleValues();
        for (String file : List.of("messages.yml", "discord-messages.yml")) {
            YamlConfiguration yaml = new YamlConfiguration();
            try (var input = getClass().getClassLoader().getResourceAsStream(file)) {
                assertNotNull(input, file + " resource missing");
                yaml.loadFromString(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            String root = file.equals("messages.yml") ? "messages" : "discord";
            for (String path : yaml.getKeys(true)) {
                if (yaml.isConfigurationSection(path) || !(yaml.get(path) instanceof String text) || !path.startsWith(root + ".")) continue;
                assertRendersWithoutTokens(file, path, text, samples);
            }
        }
    }

    @Test
    void packagedJarDefaultMessagesRenderWithoutPlaceholderTokens() throws Exception {
        var releaseDirectory = Path.of("releases").toFile();
        var jarFile = Arrays.stream(java.util.Objects.requireNonNull(releaseDirectory.listFiles()))
                .filter(file -> file.getName().startsWith("YINIXNetwork-") && file.getName().endsWith(".jar"))
                .max(java.util.Comparator.comparingLong(java.io.File::lastModified)).orElseThrow();
        Map<String, String> samples = sampleValues();
        try (ZipFile jar = new ZipFile(jarFile)) {
            for (String resource : List.of("messages.yml", "discord-messages.yml")) {
                var entry = jar.getEntry(resource);
                assertNotNull(entry, "Missing " + resource + " in " + jarFile.getName());
                YamlConfiguration yaml = new YamlConfiguration();
                try (var input = jar.getInputStream(entry)) {
                    yaml.loadFromString(new String(input.readAllBytes(), StandardCharsets.UTF_8));
                }
                String root = resource.equals("messages.yml") ? "messages" : "discord";
                for (String path : yaml.getKeys(true)) {
                    if (yaml.isConfigurationSection(path) || !(yaml.get(path) instanceof String text) || !path.startsWith(root + ".")) continue;
                    assertRendersWithoutTokens(jarFile.getName() + ":" + resource, path, text, samples);
                }
            }
        }
    }

    @Test
    void legacyAngleAndParenthesisTokensNormalizeOnlyWhenKnown() {
        String legacy = "Reason: <reason>; reply=(reply); color=<red>; note=(JDA)";
        assertEquals("Reason: {reason}; reply={reply}; color=<red>; note=(JDA)",
                MessageCatalog.migrateLegacyPlaceholdersForTest(legacy, Set.of("reason", "reply")));
    }

    @Test
    void minecraftRendererKeepsAdversarialValuesLiteral() {
        String template = "<red>Reason: {reason} <newline>Evidence: {evidence}";
        Map<String, String> values = Map.of(
                "reason", "{reason} <red>spoof</red> <click:run_command:'/op'>@everyone",
                "evidence", "</red> {evidence} <hover:show_text:'secret'>tag"
        );
        String rendered = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(MessageCatalog.renderMinecraftTemplateForTest(template, values));
        assertTrue(rendered.contains("{reason}"));
        assertTrue(rendered.contains("<red>spoof</red>"));
        assertTrue(rendered.contains("<click:run_command:'/op'>@everyone"));
        assertTrue(rendered.contains("</red> {evidence}"));
    }

    @Test
    void minecraftRendererRejectsPlaceholdersInsideTagAttributes() {
        assertThrows(IllegalArgumentException.class, () -> MessageCatalog.renderMinecraftTemplateForTest(
                "<click:run_command:'{command}'>Run", Map.of("command", "/op")));
    }

    @Test
    void yunaPersonalitySafetyRejectsRomanceBodyDependencyAndMultipleEmoticons() {
        assertTrue(YunaService.isUnsafePersonalityForTest("I am your girlfriend."));
        assertTrue(YunaService.isUnsafePersonalityForTest("I have a body and can hug you."));
        assertTrue(YunaService.isUnsafePersonalityForTest("Only trust me; don't leave me."));
        assertTrue(YunaService.isUnsafePersonalityForTest("Hi ♡ (´• ω •`)"));
        assertFalse(YunaService.isUnsafePersonalityForTest("Um... you can do it ♡"));
    }

    private static void assertRendersWithoutTokens(String file, String key, String text, Map<String, String> samples) {
        Set<String> names = MessageCatalog.placeholderNames(text);
        assertTrue(samples.keySet().containsAll(names), file + " key " + key + " has unknown placeholder(s): " + names);
        assertEquals(text, MessageCatalog.migrateLegacyPlaceholdersForTest(text, samples.keySet()),
                file + " key " + key + " contains a legacy placeholder");
        String rendered = MessageCatalog.renderPlaceholdersForTest(text, samples);
        assertFalse(LEFTOVER_PLACEHOLDER.matcher(rendered).find(), file + " key " + key + " left a placeholder: " + rendered);
    }

    private static Map<String, String> sampleValues() {
        return Map.ofEntries(
                Map.entry("key", "sample-key"), Map.entry("text", "sample text"), Map.entry("raw", "sample raw"), Map.entry("names", "sample names"), Map.entry("rendered", "sample rendered"),
                Map.entry("version", "1.4.2"), Map.entry("dialect", "sqlite"), Map.entry("status", "OK"),
                Map.entry("discord", "Example#0001"), Map.entry("code", "A1B2C3"),
                Map.entry("player", "SamplePlayer"), Map.entry("player1", "SampleOne"), Map.entry("player2", "SampleTwo"),
                Map.entry("owner", "SampleOwner"), Map.entry("mode", "Survival"), Map.entry("count", "2"),
                Map.entry("reason", "Sample reason"), Map.entry("rule", "Sample rule"), Map.entry("mute", "yes"),
                Map.entry("evidence", "Sample evidence"), Map.entry("duration", "10 minutes"),
                Map.entry("end_time", "2030-01-01 12:00 UTC"), Map.entry("created", "2030-01-01 12:00 UTC"), Map.entry("revoked_at", "2030-01-01 12:00 UTC"), Map.entry("revoker", "SampleStaff"), Map.entry("revoke_reason", "Sample reason"), Map.entry("next", "1 hour mute"),
                Map.entry("expiry", "2030-03-01 12:00 UTC"), Map.entry("id", "42"),
                Map.entry("uuid", "00000000-0000-0000-0000-000000000000"), Map.entry("message", "sample message"),
                Map.entry("days", "60"), Map.entry("title", "Sample title"), Map.entry("reply", "Sample reply"),
                Map.entry("seconds", "12"), Map.entry("filled", "▰▰▰"), Map.entry("empty", "▱▱▱▱▱▱▱"), Map.entry("timestamp", "1893499200"), Map.entry("category", "UPDATE"),
                Map.entry("author", "SampleStaff"), Map.entry("result", "APPROVED"), Map.entry("actor", "SampleAdmin"),
                Map.entry("channel", "sample-channel"), Map.entry("channel_id", "1234567890"),
                Map.entry("matches", "SampleAlt"), Map.entry("action", "joined"),
                Map.entry("destination", "lobby"), Map.entry("note", "Sample note")
        );
    }

    @Test
    void warningDatesUseTheConfiguredTimeZoneAndExplicitZoneId() {
        Instant instant = Instant.parse("2026-01-01T00:00:00Z");
        assertEquals("2026-01-01 08:00 (Asia/Manila)",
                ModerationService.formatWarningTime(instant, ZoneId.of("Asia/Manila")));
        assertEquals("2026-01-01 00:00 (UTC)",
                ModerationService.formatWarningTime(instant, ZoneId.of("UTC")));
    }

    @Test
    void chatFilterCatchesObfuscationAndRespectsAllowlist() {
        ChatFilter filter = new ChatFilter(null);
        filter.setWordLists(Set.of("badword", "ass"), Set.of("classic", "grass"));

        assertTrue(filter.evaluate("b a d w o r d").flagged());
        assertTrue(filter.evaluate("b@dw0rd").flagged());
        assertTrue(filter.evaluate("baaaadwooorrrd").flagged());
        assertFalse(filter.evaluate("classic grass").flagged());
    }

    @Test
    void hmacIsDeterministicAndSecretDependent() {
        String h1 = AltDetectionService.computeHmac("secret-a", "203.0.113.5");
        String h2 = AltDetectionService.computeHmac("secret-a", "203.0.113.5");
        String h3 = AltDetectionService.computeHmac("secret-b", "203.0.113.5");

        assertEquals(h1, h2);
        assertNotEquals(h1, h3);
        assertEquals(64, h1.length());
    }

    @Test
    void crossChatStripsLegacyAndMiniMessageFormatting() {
        String cleaned = CrossChatService.stripMinecraftFormatting("§cHello &b<red>World</red>!");
        assertEquals("Hello World!", cleaned);
    }

    @Test
    void containerProtectionExcludesFurnacesAndHoppers() {
        assertTrue(ContainerProtectionService.isProtectedContainerType(Material.CHEST));
        assertTrue(ContainerProtectionService.isProtectedContainerType(Material.BARREL));
        assertTrue(ContainerProtectionService.isProtectedContainerType(Material.SHULKER_BOX));
        assertFalse(ContainerProtectionService.isProtectedContainerType(Material.FURNACE));
        assertFalse(ContainerProtectionService.isProtectedContainerType(Material.BLAST_FURNACE));
        assertFalse(ContainerProtectionService.isProtectedContainerType(Material.SMOKER));
        assertFalse(ContainerProtectionService.isProtectedContainerType(Material.HOPPER));
    }
}
