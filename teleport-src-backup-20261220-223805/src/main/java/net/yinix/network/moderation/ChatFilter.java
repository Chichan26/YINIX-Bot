package net.yinix.network.moderation;

import net.yinix.network.api.ChatFilterService;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Step 6: Chat filter catching spacing, repeated letters, and symbol substitution with allowlist.
 */
public final class ChatFilter implements ChatFilterService {
    private static final Pattern DIACRITICS = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200B-\\u200D\\uFEFF]");
    private static final Pattern REPEATS = Pattern.compile("(.)\\1{2,}");

    private volatile Set<String> blockedWords = Set.of();
    private volatile Set<String> allowList = Set.of();

    public ChatFilter(Plugin plugin) {
        if (plugin != null) {
            File file = new File(plugin.getDataFolder(), "filter-words.yml");
            if (!file.exists()) {
                plugin.saveResource("filter-words.yml", false);
            }
            YamlConfiguration cfg = YamlConfiguration.loadConfiguration(file);
            setWordLists(new HashSet<>(cfg.getStringList("blocked")), new HashSet<>(cfg.getStringList("allowlist")));
        }
    }

    public void setWordLists(Set<String> blocked, Set<String> allow) {
        Set<String> b = new HashSet<>();
        for (String w : blocked) b.add(w.toLowerCase());
        Set<String> a = new HashSet<>();
        for (String w : allow) a.add(w.toLowerCase());
        this.blockedWords = b;
        this.allowList = a;
    }

    @Override
    public FilterResult evaluate(String input) {
        if (input == null || input.isBlank()) {
            return new FilterResult(false, null, input);
        }
        String norm = normalize(input);
        String[] tokens = norm.split("\\s+");
        StringBuilder filteredTokens = new StringBuilder();
        for (String t : tokens) {
            if (!allowList.contains(t)) {
                filteredTokens.append(t).append(' ');
            }
        }
        String spaceCollapsed = filteredTokens.toString().replace(" ", "");
        String withSpaces = filteredTokens.toString();

        for (String bad : blockedWords) {
            if (withSpaces.contains(bad) || spaceCollapsed.contains(bad)) {
                return new FilterResult(true, bad, input);
            }
        }
        return new FilterResult(false, null, input);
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
