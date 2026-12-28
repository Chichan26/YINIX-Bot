package net.yinix.network.moderation;

import net.yinix.network.api.ChatFilterService;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Step 6: Chat filter catching spacing, repeated letters, and symbol substitution with allowlist.
 */
public final class ChatFilter implements ChatFilterService {
    private static final Pattern DIACRITICS = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200D\\uFEFF]");
    private static final Pattern REPEATS = Pattern.compile("(.)\\1{2,}");

    private final Plugin plugin;
    private volatile Set<String> blockedWords = Set.of();
    private volatile Set<String> allowList = Set.of();

    public ChatFilter(Plugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        if (plugin == null) return;
        File file = new File(plugin.getDataFolder(), "filter-words.yml");
        if (!file.exists()) {
            plugin.saveResource("filter-words.yml", false);
        }
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(file);
        setWordLists(new HashSet<>(cfg.getStringList("blocked")), new HashSet<>(cfg.getStringList("allowlist")));
    }

    public void setWordLists(Set<String> blocked, Set<String> allow) {
        Set<String> b = new HashSet<>();
        for (String w : blocked) {
            if (w != null && !w.isBlank()) b.add(w.toLowerCase().trim());
        }
        Set<String> a = new HashSet<>();
        for (String w : allow) {
            if (w != null && !w.isBlank()) a.add(w.toLowerCase().trim());
        }
        this.blockedWords = Set.copyOf(b);
        this.allowList = Set.copyOf(a);
    }

    @Override
    public FilterResult evaluate(String input) {
        if (input == null || input.isBlank()) {
            return new FilterResult(false, null, input);
        }
        String norm = normalize(input);
        String[] rawTokens = norm.split("\\s+");

        // Collect non-allowlisted tokens and also collapse runs of short (1-2 char) spaced-out evasion tokens
        // like "b a d w o r d" or "ba d wo rd" without gluing unrelated full words together ("as soon" / "pass soon").
        List<String> candidates = new ArrayList<>();
        StringBuilder spacedRun = new StringBuilder();
        for (String token : rawTokens) {
            if (token.isEmpty()) continue;
            if (allowList.contains(token)) {
                flushRun(spacedRun, candidates);
                continue;
            }
            candidates.add(token);
            if (token.length() <= 2) {
                spacedRun.append(token);
            } else {
                flushRun(spacedRun, candidates);
            }
        }
        flushRun(spacedRun, candidates);

        for (String bad : blockedWords) {
            for (String candidate : candidates) {
                if (bad.length() <= 3) {
                    if (candidate.equals(bad)) {
                        return new FilterResult(true, bad, input);
                    }
                } else if (candidate.contains(bad)) {
                    return new FilterResult(true, bad, input);
                }
            }
        }
        return new FilterResult(false, null, input);
    }

    private static void flushRun(StringBuilder run, List<String> candidates) {
        if (run.length() >= 3) {
            candidates.add(run.toString());
        }
        run.setLength(0);
    }

    public static String normalize(String input) {
        String s = Normalizer.normalize(input, Normalizer.Form.NFKD);
        s = DIACRITICS.matcher(s).replaceAll("");
        s = ZERO_WIDTH.matcher(s).replaceAll("");
        s = s.toLowerCase()
                .replace('@', 'a')
                .replace('3', 'e')
                .replace('1', 'i')
                .replace('!', 'i')
                .replace('0', 'o')
                .replace('$', 's')
                .replace('7', 't');
        s = REPEATS.matcher(s).replaceAll("$1");
        return s.replaceAll("[^a-z0-9\\s]", "");
    }
}
