package io.exoreaction.synthesis.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the scalar keys of a markdown file's YAML front matter at query time.
 *
 * <p>Exported issues, PRs, ADRs and meeting notes usually carry {@code created},
 * {@code state} or {@code date} in front matter. The index does not keep those fields,
 * so a search hit cannot say when a document is from. Only {@code key: value} lines
 * at the top level are read; lists, nested maps and multi-line values are skipped, and
 * front matter longer than {@link #MAX_LINES} lines is not read at all.
 */
final class FrontMatterReader {

    static final int MAX_LINES = 60;
    static final int MAX_KEYS = 20;
    static final int MAX_VALUE_CHARS = 200;

    /** Keys tried, in order, to date a document. */
    static final String[] DATE_KEYS = {"created", "date", "created_at", "updated"};

    private static final Pattern KEY_VALUE = Pattern.compile("^([A-Za-z_][\\w.-]*):\\s*(.*)$");
    private static final Pattern QUOTED_WITH_COMMENT = Pattern.compile("(\"[^\"]*\"|'[^']*')\\s+#.*");
    private static final Pattern ISO_DATE = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})");

    private FrontMatterReader() {}

    /** Scalar front matter keys of a MARKDOWN file, or an empty map. Never throws. */
    static Map<String, String> read(Path file, String fileType) {
        if (file == null || !"MARKDOWN".equals(fileType)) return Map.of();
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(file), decoder))) {
            String first = reader.readLine();
            if (first == null || !first.strip().equals("---")) return Map.of();
            Map<String, String> out = new LinkedHashMap<>();
            String line;
            int n = 0;
            while ((line = reader.readLine()) != null && n++ < MAX_LINES) {
                if (line.stripTrailing().equals("---")) return out;
                if (line.startsWith(" ") || line.startsWith("\t") || line.startsWith("-")) continue;
                Matcher m = KEY_VALUE.matcher(line);
                if (!m.matches() || out.size() >= MAX_KEYS) continue;
                String value = m.group(2).strip();
                boolean quoted = value.startsWith("\"") || value.startsWith("'");
                if (!quoted) value = value.replaceFirst("(^|\\s+)#.*$", "");
                if (value.isEmpty() || value.startsWith("[") || value.startsWith("{")
                        || value.matches("[|>][+-]?\\d?[+-]?")) {
                    continue;
                }
                value = unquote(value);
                out.put(m.group(1), value.length() > MAX_VALUE_CHARS
                        ? value.substring(0, MAX_VALUE_CHARS) + "…" : value);
            }
            return Map.of(); // no closing delimiter within MAX_LINES: not front matter
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
    }

    /** The ISO date (yyyy-MM-dd) of the first date key present, if any. */
    static Optional<String> date(Map<String, String> frontMatter) {
        for (String key : DATE_KEYS) {
            String v = frontMatter.get(key);
            if (v != null) {
                Matcher m = ISO_DATE.matcher(v);
                if (m.find()) return Optional.of(m.group(1));
            }
        }
        return Optional.empty();
    }

    private static String unquote(String v) {
        Matcher commented = QUOTED_WITH_COMMENT.matcher(v);
        if (commented.matches()) v = commented.group(1);
        if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\""))
                || (v.startsWith("'") && v.endsWith("'")))) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }
}
