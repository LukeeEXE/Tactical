package dev.tactical.engine.moderation;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Finds banned words and phrases in chat text or speech transcripts, grouped in categories (e.g. racial, homophobic,
 * sexist). Common evasions are undone before matching: letter look-alikes ({@code 1 -> i}, {@code 3 -> e},
 * {@code @ -> a}...), accents, stretched letters ({@code niiice}) and letters split by one symbol or space
 * ({@code w.o.r.d}, {@code w o r d}). Matches are whole words only (so a banned word inside a longer innocent word does
 * not count); longer entries (5+ letters) also match with a short ending added (plurals and the like). Phrases (entries
 * with spaces) match their words in order with anything non-alphabetic between them. Pure and thread-safe.
 */
public final class WordFilter {

    /** What was found: the category and the list entry. */
    public record Match(String category, String entry) {
    }

    private record Rule(String category, String entry, Pattern pattern) {
    }

    private final List<Rule> rules = new ArrayList<>();

    /** {@code categories}: category name -> entries (words or phrases), case-insensitive. */
    public WordFilter(Map<String, List<String>> categories) {
        for (Map.Entry<String, List<String>> c : new LinkedHashMap<>(categories).entrySet()) {
            for (String raw : c.getValue()) {
                String entry = clean(raw).trim();
                if (entry.isEmpty()) continue;
                rules.add(new Rule(c.getKey(), entry, compile(entry)));
            }
        }
    }

    public int size() {
        return rules.size();
    }

    /** The first banned word or phrase in {@code text}, if any. */
    public Optional<Match> find(String text) {
        if (text == null || text.isBlank()) return Optional.empty();
        String t = normalize(text);
        for (Rule r : rules) if (r.pattern().matcher(t).find()) return Optional.of(new Match(r.category(), r.entry()));
        return Optional.empty();
    }

    /** Lowercase, no accents, look-alike characters as letters, apostrophes dropped, everything else kept. */
    static String normalize(String text) {
        String s = Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
        StringBuilder b = new StringBuilder(s.length());
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '0' -> b.append('o');
                case '1', '!', '|' -> b.append('i');
                case '3' -> b.append('e');
                case '4', '@' -> b.append('a');
                case '5', '$' -> b.append('s');
                case '7', '+' -> b.append('t');
                case '8' -> b.append('b');
                case '9' -> b.append('g');
                case '\'', '’', '`' -> { } // can't -> cant
                default -> b.append(ch);
            }
        }
        return b.toString();
    }

    /** A list entry in the same form as normalized text: letters and single spaces only. */
    private static String clean(String raw) {
        return normalize(raw).replaceAll("[^a-z]+", " ");
    }

    /**
     * Each letter may repeat ({@code a+}) and be followed by one separator (not a letter) before the next; words of a
     * phrase may have anything non-alphabetic between them. Not preceded / followed by another letter (whole words),
     * except a short ending for entries of 5+ letters.
     */
    private static Pattern compile(String entry) {
        StringBuilder p = new StringBuilder("(?<![a-z])");
        String[] words = entry.split(" ");
        for (int w = 0; w < words.length; w++) {
            if (w > 0) p.append("[^a-z]+");
            String word = words[w];
            for (int i = 0; i < word.length(); i++) {
                if (i > 0) p.append("[^a-z]?");
                p.append(Pattern.quote(String.valueOf(word.charAt(i)))).append('+');
            }
        }
        String last = words[words.length - 1];
        p.append(last.length() >= 5 ? "(?:[a-z]{0,3})" : "(?:s|z)?");
        p.append("(?![a-z])");
        return Pattern.compile(p.toString());
    }
}
