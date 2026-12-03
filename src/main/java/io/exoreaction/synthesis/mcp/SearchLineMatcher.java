package io.exoreaction.synthesis.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Finds the lines of a search hit that contain the query terms, with 1-based line numbers.
 *
 * <p>The index stores a summary per file, not its content, so a code hit's snippet is
 * only "TypeScript source, N lines of code". Reading the matched file at query time gives
 * agents the exact location to cite or open without a follow-up grep. Only text file
 * types are read, and only files up to {@link #MAX_FILE_BYTES}.
 */
final class SearchLineMatcher {

    /** File types whose content is plain text and worth scanning line by line. */
    static final Set<String> TEXT_TYPES = Set.of("CODE", "MARKDOWN", "YAML", "JSON", "CONFIG");

    static final long MAX_FILE_BYTES = 2L * 1024 * 1024;
    /** Only the top hits (per workspace) are read, so a limit=200 search stays cheap. */
    static final int MAX_MATCHED_RESULTS = 20;
    static final int MAX_LINE_CHARS = 240;

    record LineMatch(int line, String text) {}

    private record Candidate(int line, String text, int distinctTerms) {}

    private SearchLineMatcher() {}

    /**
     * Extracts lower-cased search terms from a Lucene query: drops boolean operators and
     * excluded terms ({@code NOT x}, {@code -x}), keeps the value of a {@code field:value}
     * term, and strips Lucene syntax characters (an inner hyphen, as in {@code beat-grid},
     * is kept). Terms shorter than two characters are ignored.
     */
    static List<String> terms(String query) {
        Set<String> out = new LinkedHashSet<>();
        if (query == null) return List.of();
        boolean excludeNext = false;
        for (String part : query.trim().split("\\s+")) {
            if (part.equals("AND") || part.equals("OR")) continue;
            if (part.equals("NOT")) {
                excludeNext = true;
                continue;
            }
            if (excludeNext || part.startsWith("-") || part.startsWith("!")) {
                excludeNext = false;
                continue;
            }
            int colon = part.lastIndexOf(':');
            String value = colon >= 0 ? part.substring(colon + 1) : part;
            String term = value.replaceAll("[~^][0-9.]*$", "")
                    .replaceAll("[+*?~^\"()\\[\\]{}\\\\]", "")
                    .replaceAll("^-+|-+$", "")
                    .trim().toLowerCase(Locale.ROOT);
            if (term.length() >= 2) out.add(term);
        }
        return List.copyOf(out);
    }

    /**
     * Returns up to {@code max} matching lines of {@code file}, in line order. Lines that
     * contain more distinct query terms are preferred; ties go to the earlier line.
     * Returns an empty list for non-text types, missing or oversized files, read errors,
     * a query without usable terms, or {@code max <= 0}.
     */
    static List<LineMatch> find(Path file, String fileType, String query, int max) {
        if (max <= 0 || file == null || fileType == null || !TEXT_TYPES.contains(fileType)) {
            return List.of();
        }
        List<String> terms = terms(query);
        if (terms.isEmpty()) return List.of();
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_FILE_BYTES) return List.of();
        } catch (IOException e) {
            return List.of();
        }

        List<Candidate> candidates = new ArrayList<>();
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(file), decoder))) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                String lower = line.toLowerCase(Locale.ROOT);
                int distinct = 0;
                for (String term : terms) {
                    if (lower.contains(term)) distinct++;
                }
                if (distinct > 0) {
                    candidates.add(new Candidate(lineNo, line, distinct));
                }
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }

        return candidates.stream()
                .sorted(Comparator.comparingInt(Candidate::distinctTerms).reversed()
                        .thenComparingInt(Candidate::line))
                .limit(max)
                .sorted(Comparator.comparingInt(Candidate::line))
                .map(c -> new LineMatch(c.line(), clip(c.text(), terms)))
                .toList();
    }

    /** Strips indentation and cuts long lines to a window around the first matched term. */
    static String clip(String line, List<String> terms) {
        String text = line.strip();
        if (text.length() <= MAX_LINE_CHARS) return text;
        String lower = text.toLowerCase(Locale.ROOT);
        int pos = terms.stream().mapToInt(lower::indexOf).filter(i -> i >= 0).min().orElse(0);
        int start = Math.max(0, Math.min(pos - MAX_LINE_CHARS / 3, text.length() - MAX_LINE_CHARS));
        int end = start + MAX_LINE_CHARS;
        return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
    }
}
