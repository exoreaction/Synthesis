package io.exoreaction.synthesis.skills;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Matches Claude Code skill files against a query using keyword scoring.
 *
 * <p>Scans a skills directory and scores each skill against the query. Two layouts
 * are read: flat {@code <name>.yaml}/{@code .yml} files, and Claude Code's
 * {@code <name>/SKILL.md} (YAML front matter, markdown body as instructions).
 * When both exist for one skill name, it is reported once. Scoring:
 * <ul>
 *   <li>Trigger phrase exact match → 5 pts each</li>
 *   <li>Name / description keyword overlap → 2 pts per match</li>
 *   <li>Instructions keyword overlap → 1 pt per match</li>
 * </ul>
 *
 * <p>No Lucene dependency — skills directories are small (~200 files) and
 * an in-memory linear scan is fast enough.
 */
public class SkillMatcher {

    /** A single skill match result. */
    public record SkillMatch(
            String skillName,
            Path filePath,
            double score,
            List<String> matchedTerms,
            String firstLine
    ) {}

    /**
     * Scans {@code skillsDir} and returns up to {@code topN} skills ranked
     * by relevance to {@code query}.
     *
     * @param skillsDir skills directory (flat YAML files and/or {@code <name>/SKILL.md})
     * @param query     natural-language task description
     * @param topN      maximum number of results to return
     * @return ranked list of matches, highest score first; empty list if dir absent
     */
    public static List<SkillMatch> match(Path skillsDir, String query, int topN) {
        if (skillsDir == null || !Files.isDirectory(skillsDir)) {
            return List.of();
        }

        Set<String> queryTerms = tokenise(query);
        if (queryTerms.isEmpty()) {
            return List.of();
        }

        return rank(skillFiles(skillsDir), queryTerms, topN);
    }

    /**
     * Scores a pre-built list of skill file paths against {@code query}.
     * Use this when you want to avoid re-scanning the directory (e.g. to exclude
     * files created during the current run).
     *
     * @param skillFiles pre-collected skill files ({@code *.yaml}/{@code *.yml} or {@code SKILL.md})
     * @param query      natural-language task description
     * @param topN       maximum number of results to return
     * @return ranked list of matches, highest score first; empty list if input is empty
     */
    public static List<SkillMatch> match(Collection<Path> skillFiles, String query, int topN) {
        if (skillFiles == null || skillFiles.isEmpty()) {
            return List.of();
        }
        Set<String> queryTerms = tokenise(query);
        if (queryTerms.isEmpty()) {
            return List.of();
        }
        return rank(skillFiles, queryTerms, topN);
    }

    /** Scores each file, keeps the best-scoring entry per skill name, ranks by score. */
    private static List<SkillMatch> rank(Collection<Path> files, Set<String> queryTerms, int topN) {
        Map<String, SkillMatch> best = new LinkedHashMap<>();
        for (Path file : files) {
            SkillMatch m = scoreFile(file, queryTerms);
            if (m != null && m.score() > 0) {
                best.merge(m.skillName(), m, (a, b) -> b.score() > a.score() ? b : a);
            }
        }
        return best.values().stream()
                .sorted(Comparator.comparingDouble(SkillMatch::score).reversed())
                .limit(topN)
                .collect(Collectors.toList());
    }

    /**
     * The skill files in {@code skillsDir}: flat {@code *.yaml}/{@code *.yml} files directly
     * inside it, and {@code <name>/SKILL.md} in its immediate subdirectories. Sorted by path.
     *
     * @param skillsDir skills directory
     * @return skill files; empty list if dir absent or unreadable
     */
    public static List<Path> skillFiles(Path skillsDir) {
        if (skillsDir == null || !Files.isDirectory(skillsDir)) {
            return List.of();
        }
        try (Stream<Path> paths = Files.list(skillsDir)) {
            return paths
                    .map(p -> Files.isDirectory(p) ? p.resolve(SKILL_MD) : p)
                    .filter(p -> isFlatYaml(p) || (isSkillMd(p) && Files.isRegularFile(p)))
                    .sorted()
                    .collect(Collectors.toList());
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * Lists all skills in {@code skillsDir} with name and first line of description.
     *
     * @param skillsDir skills directory (flat YAML files and/or {@code <name>/SKILL.md})
     * @return all skills with score 0 (unranked), one per name, sorted by name; empty list if dir absent
     */
    public static List<SkillMatch> list(Path skillsDir) {
        if (skillsDir == null || !Files.isDirectory(skillsDir)) {
            return List.of();
        }

        // One entry per skill name; SKILL.md wins over a flat YAML file of the same name.
        Map<String, SkillMatch> byName = new TreeMap<>();
        for (Path file : skillFiles(skillsDir)) {
            SkillMatch m = parseSkillMeta(file);
            if (m != null && (!byName.containsKey(m.skillName()) || isSkillMd(file))) {
                byName.put(m.skillName(), m);
            }
        }
        return new ArrayList<>(byName.values());
    }

    /**
     * Counts immediate subdirectories of {@code skillsDir} containing a
     * {@code SKILL.md} file — Claude Code's native skill format, which
     * {@link #match} and {@link #list} read alongside flat YAML files.
     *
     * @param skillsDir directory to check
     * @return number of subdirectory-format skills found; 0 if dir absent
     */
    public static int countSubdirectorySkills(Path skillsDir) {
        if (skillsDir == null || !Files.isDirectory(skillsDir)) {
            return 0;
        }
        try (Stream<Path> paths = Files.list(skillsDir)) {
            return (int) paths
                    .filter(Files::isDirectory)
                    .filter(dir -> Files.isRegularFile(dir.resolve("SKILL.md")))
                    .count();
        } catch (IOException e) {
            return 0;
        }
    }

    // -----------------------------------------------------------------------
    // Internal helpers
    // -----------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static SkillMatch scoreFile(Path file, Set<String> queryTerms) {
        Map<String, Object> data = parseSkill(file);
        if (data == null) return null;

        String name = str(data, "name");
        if (name == null || name.isBlank()) {
            name = defaultName(file);
        }
        String description = str(data, "description");
        String instructions = str(data, "instructions");

        // trigger_phrases (top level, or under metadata: in SKILL.md front matter)
        List<String> triggers = new ArrayList<>();
        Object tp = data.get("trigger_phrases");
        if (tp == null && data.get("metadata") instanceof Map<?, ?> meta) {
            tp = meta.get("trigger_phrases");
        }
        if (tp instanceof List<?> tpList) {
            for (Object item : tpList) {
                if (item instanceof String s) triggers.add(s.toLowerCase());
            }
        }

        double score = 0;
        Set<String> matched = new LinkedHashSet<>();

        // Trigger phrase match: 5 pts per matched term (ensuring triggers outrank description matches)
        for (String trigger : triggers) {
            Set<String> trigTerms = tokenise(trigger);
            if (!Collections.disjoint(trigTerms, queryTerms)) {
                long overlap = trigTerms.stream().filter(queryTerms::contains).count();
                double fraction = trigTerms.isEmpty() ? 0 : (double) overlap / trigTerms.size();
                if (fraction >= 0.5) {
                    score += 5 * overlap;
                    matched.addAll(trigTerms.stream().filter(queryTerms::contains).collect(Collectors.toList()));
                }
            }
        }

        // Name + description: 2 pts per matched term
        Set<String> nameTerms = tokenise(name + " " + (description != null ? description : ""));
        for (String term : queryTerms) {
            if (nameTerms.contains(term)) {
                score += 2;
                matched.add(term);
            }
        }

        // Instructions: 1 pt per matched term
        if (instructions != null && !instructions.isBlank()) {
            Set<String> instrTerms = tokenise(instructions);
            for (String term : queryTerms) {
                if (instrTerms.contains(term) && !matched.contains(term)) {
                    score += 1;
                    matched.add(term);
                }
            }
        }

        if (score == 0) return null;

        String firstLine = description != null ? description : name;
        return new SkillMatch(name, file, score, List.copyOf(matched), firstLine);
    }

    @SuppressWarnings("unchecked")
    private static SkillMatch parseSkillMeta(Path file) {
        Map<String, Object> data = parseSkill(file);
        if (data == null) return null;

        String name = str(data, "name");
        if (name == null || name.isBlank()) {
            name = defaultName(file);
        }
        String description = str(data, "description");
        String firstLine = description != null ? description : name;

        return new SkillMatch(name, file, 0, List.of(), firstLine);
    }

    private static final String SKILL_MD = "SKILL.md";

    private static boolean isFlatYaml(Path p) {
        String n = p.getFileName().toString();
        return (n.endsWith(".yaml") || n.endsWith(".yml")) && Files.isRegularFile(p);
    }

    private static boolean isSkillMd(Path p) {
        return SKILL_MD.equals(p.getFileName().toString());
    }

    /** Skill name when none is declared: the directory name for SKILL.md, else the file stem. */
    private static String defaultName(Path file) {
        if (isSkillMd(file) && file.getParent() != null) {
            return file.getParent().getFileName().toString();
        }
        return file.getFileName().toString().replaceAll("\\.ya?ml$", "");
    }

    private static Map<String, Object> parseSkill(Path file) {
        return isSkillMd(file) ? parseSkillMd(file) : parseYaml(file);
    }

    /**
     * Reads a {@code SKILL.md}: the YAML front matter between the leading {@code ---}
     * lines, plus the markdown body as {@code instructions} unless the front matter sets it.
     * Returns null when there is no terminated front matter.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseSkillMd(Path file) {
        try {
            List<String> lines = Files.readAllLines(file);
            if (lines.isEmpty() || !lines.get(0).strip().equals("---")) return null;
            int end = -1;
            for (int i = 1; i < lines.size(); i++) {
                if (lines.get(i).strip().equals("---")) { end = i; break; }
            }
            if (end < 0) return null;
            Object parsed = new Yaml().load(String.join("\n", lines.subList(1, end)));
            Map<String, Object> data = parsed instanceof Map<?, ?> m
                    ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
            data.putIfAbsent("instructions", String.join("\n", lines.subList(end + 1, lines.size())));
            return data;
        } catch (Exception ignored) {
            // Malformed front matter or IO error — skip file
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseYaml(Path file) {
        try (InputStream is = Files.newInputStream(file)) {
            Yaml yaml = new Yaml();
            Object parsed = yaml.load(is);
            if (parsed instanceof Map<?, ?> m) {
                return (Map<String, Object>) m;
            }
        } catch (Exception ignored) {
            // Malformed YAML or IO error — skip file
        }
        return null;
    }

    private static String str(Map<String, Object> data, String key) {
        Object v = data.get(key);
        return v instanceof String s ? s : null;
    }

    /** Splits text into lowercase tokens, filtering short stop words. */
    static Set<String> tokenise(String text) {
        if (text == null || text.isBlank()) return Set.of();
        Set<String> tokens = new HashSet<>();
        for (String word : text.toLowerCase().split("[^a-z0-9]+")) {
            if (word.length() >= 3 && !STOP_WORDS.contains(word)) {
                tokens.add(word);
            }
        }
        return tokens;
    }

    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "from", "this", "that", "are", "was",
            "all", "can", "use", "used", "how", "what", "when", "where", "which",
            "not", "but", "you", "your", "its", "has", "have", "will", "each"
    );
}
