package io.exoreaction.synthesis.graph;

import io.exoreaction.synthesis.graph.CodeGraphRepository.CodeDependency;
import io.exoreaction.synthesis.graph.CodeGraphRepository.CrossFormatLinkRecord;
import io.exoreaction.synthesis.graph.lang.Declaration;
import io.exoreaction.synthesis.graph.lang.Ext;
import io.exoreaction.synthesis.graph.lang.ExclusionRules;
import io.exoreaction.synthesis.graph.lang.JavaLanguageExtractor;
import io.exoreaction.synthesis.graph.lang.KotlinLanguageExtractor;
import io.exoreaction.synthesis.graph.lang.LanguageExtractor;
import io.exoreaction.synthesis.graph.lang.TypeScriptLanguageExtractor;
import io.exoreaction.synthesis.graph.lang.RawEdge;
import io.exoreaction.synthesis.graph.lang.ResolutionKey;
import io.exoreaction.synthesis.graph.lang.Resolver;
import io.exoreaction.synthesis.index.SearchResult;
import io.exoreaction.synthesis.util.FileUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Orchestrates code dependency extraction and persists it to the code knowledge graph
 * tables via {@link CodeGraphRepository}.
 *
 * <p>Per-language extraction lives behind the {@link io.exoreaction.synthesis.graph.lang.LanguageExtractor}
 * seam (ADR-0001): this class owns only the shared concerns -- the {@link #REGISTRY}, the
 * two-pass (declare across all languages, then resolve edges via {@link Resolver}),
 * persistence, incremental scoping, and the Java-coupled cross-format step
 * ({@link CrossFormatLinker}). A new language is added by registering one
 * {@code LanguageExtractor}; nothing else here changes.
 *
 * <p>Supports both full extraction and incremental updates for changed files.
 */
public class CodeGraphExtractor {

    private static final Logger LOG = Logger.getLogger(CodeGraphExtractor.class.getName());

    /** Directory names excluded by default (duplicates, vendored code). */
    private static final Set<String> ARCHIVE_DIR_NAMES = Set.of(
            "archive", "vendor", "node_modules"
    );

    /**
     * The per-language extraction seam (ADR-0001). A new language slots in by adding one
     * {@link LanguageExtractor} here -- the orchestrator drives them uniformly, so nothing
     * else in this file changes (the acceptance criterion: a Go extractor touches only this line).
     *
     * <p>Genuinely a constant: the extractors are stateless, so one shared immutable list
     * serves every {@code CodeGraphExtractor} instance.
     */
    private static final List<LanguageExtractor> REGISTRY =
            List.of(new JavaLanguageExtractor(), new KotlinLanguageExtractor(), new TypeScriptLanguageExtractor());

    private final CodeGraphRepository repository;
    private final CrossFormatLinker crossFormatLinker;
    private boolean includeArchives = false;

    public CodeGraphExtractor() {
        this.repository = new CodeGraphRepository();
        this.crossFormatLinker = new CrossFormatLinker();
    }

    public CodeGraphExtractor(CodeGraphRepository repository, CrossFormatLinker crossFormatLinker) {
        this.repository = repository;
        this.crossFormatLinker = crossFormatLinker;
    }

    /**
     * When set to {@code true}, archive/vendor/node_modules directories are
     * included in the code graph analysis. Default is {@code false}.
     *
     * @param includeArchives whether to include archive directories
     */
    public void setIncludeArchives(boolean includeArchives) {
        this.includeArchives = includeArchives;
    }

    /**
     * Full extraction: scans every registered language's files under workspaceRoot,
     * extracts dependencies, and persists them. Clears existing data first.
     *
     * @param workspaceRoot root of the workspace to scan
     * @param conn          database connection
     * @return extraction statistics
     */
    public CodeGraphStats extractAndPersist(Path workspaceRoot, Connection conn) throws SQLException, IOException {
        long start = System.currentTimeMillis();
        String wsPath = workspaceRoot.toString();

        // Clear existing data for this workspace
        repository.deleteAllDependencies(conn, wsPath);
        repository.deleteAllCrossFormatLinks(conn, wsPath);

        // Pass 1 (declarations, always full): for every language in the registry, discover files
        // and register declared identities + resolver fallback indexes before any edge resolves.
        ExclusionRules excl = new ExclusionRules(includeArchives);
        Map<String, String> classToFile = new HashMap<>();
        Map<String, List<String>> packageFunctionFiles = new HashMap<>();
        Map<String, String> tsPathIndex = new HashMap<>();
        Set<String> packages = new HashSet<>();

        List<Path> javaFiles = List.of();
        int totalFiles = 0;
        List<Map.Entry<LanguageExtractor, List<Map.Entry<Path, List<Declaration>>>>> work = new ArrayList<>();
        for (LanguageExtractor lang : REGISTRY) {
            List<Path> files = lang.findFiles(workspaceRoot, excl);
            totalFiles += files.size();
            // Cross-format linking (below) is Java-coupled and lives outside the seam (ADR sub-decision 4).
            if (lang.languageId().equals("java")) javaFiles = files;
            work.add(Map.entry(lang, registerDeclarations(lang, workspaceRoot, files,
                    classToFile, packageFunctionFiles, tsPathIndex, packages)));
        }

        Map<String, List<String>> simpleNameIndex = Resolver.buildSimpleNameIndex(classToFile);
        Resolver resolver = new Resolver(classToFile, simpleNameIndex, packageFunctionFiles, tsPathIndex);

        long now = Instant.now().getEpochSecond();

        // Pass 2 (edges): resolve each edge against the full index and persist rows.
        PersistedRows rows = new PersistedRows();
        for (Map.Entry<LanguageExtractor, List<Map.Entry<Path, List<Declaration>>>> w : work) {
            persistEdges(w.getKey(), workspaceRoot, w.getValue(), resolver, conn, wsPath, now, rows);
        }

        // Cross-format links (SQL -> Java)
        int crossLinks = extractCrossFormatLinks(workspaceRoot, conn, javaFiles, now);

        long elapsed = System.currentTimeMillis() - start;
        return new CodeGraphStats(totalFiles, rows.total(),
                crossLinks, packages.size(), rows.external(), elapsed, Instant.now());
    }

    /**
     * Incremental update: re-extracts only the given changed files.
     * Deletes old edges for those files, then re-extracts.
     *
     * <p>A changed file that no longer exists has its rows deleted rather than skipped (#460),
     * and files whose edges the change can re-resolve are pulled in as well (#459): a row is
     * only ever rewritten by its own source file, so an edge that resolved to a now-deleted
     * file, or one stored as external before its target existed, would otherwise stay wrong
     * until the next full extract.
     *
     * @param workspaceRoot workspace root
     * @param conn          database connection
     * @param changedFiles  set of changed file paths (relative to workspace root)
     * @return extraction statistics
     */
    public CodeGraphStats incrementalUpdate(Path workspaceRoot, Connection conn,
                                             Set<Path> changedFiles) throws SQLException, IOException {
        long start = System.currentTimeMillis();
        String wsPath = workspaceRoot.toString();

        // Build the full index across the whole workspace (all languages) so resolution is
        // correct even when only one side of a cross-language reference changed.
        ExclusionRules excl = new ExclusionRules(includeArchives);
        Map<String, String> classToFile = new HashMap<>();
        Map<String, List<String>> packageFunctionFiles = new HashMap<>();
        Map<String, String> tsPathIndex = new HashMap<>();

        List<Path> javaFiles = List.of();
        for (LanguageExtractor lang : REGISTRY) {
            List<Path> files = lang.findFiles(workspaceRoot, excl);
            // Cross-format linking is Java-coupled and lives outside the seam (ADR sub-decision 4).
            if (lang.languageId().equals("java")) javaFiles = files;
            registerDeclarations(lang, workspaceRoot, files,
                    classToFile, packageFunctionFiles, tsPathIndex, null);
        }

        Map<String, List<String>> simpleNameIndex = Resolver.buildSimpleNameIndex(classToFile);
        Resolver resolver = new Resolver(classToFile, simpleNameIndex, packageFunctionFiles, tsPathIndex);

        PersistedRows rows = new PersistedRows();
        Set<String> packages = new HashSet<>();
        long now = Instant.now().getEpochSecond();
        int filesProcessed = 0;

        // Files whose own rows were rewritten, and files that only need re-resolving because a
        // *target* of theirs moved in or out of the workspace (#459).
        Set<String> processed = new LinkedHashSet<>();
        Set<String> reresolve = new LinkedHashSet<>();

        for (Path changedFile : changedFiles) {
            Path fullPath = changedFile.isAbsolute() ? changedFile : workspaceRoot.resolve(changedFile);
            String relPath = workspaceRoot.relativize(fullPath).toString();

            if (!Files.exists(fullPath)) {
                // The file is gone (#460). Its outgoing rows have to go with it -- skipping the
                // path, as this loop used to, left the whole fan-out of a deleted file in the
                // graph until the next full extract. Everything that resolved *to* it now points
                // at a ghost, so those sources need re-resolving too.
                repository.deleteDependenciesForFile(conn, wsPath, relPath);
                for (CodeDependency incoming : repository.getIncomingForFile(conn, wsPath, relPath)) {
                    reresolve.add(incoming.sourceFile());
                }
                continue;
            }

            LanguageExtractor lang = extractorFor(fullPath);
            if (lang == null) continue; // not a language we extract

            filesProcessed++;
            processed.add(relPath);

            // Delete old edges for this file, then re-extract via its language.
            repository.deleteDependenciesForFile(conn, wsPath, relPath);
            persistChangedFile(lang, workspaceRoot, fullPath,
                    resolver, packages, conn, wsPath, relPath, now, rows);
        }

        // An edge written while its target was unresolvable is stored as external, and its own
        // source file may never change again -- so nothing would ever revisit it (#459). Every
        // declaration a changed file provides can un-strand such rows: find the sources that gave
        // up on exactly that declaration and re-resolve them.
        for (Map.Entry<String, String> declaration : classToFile.entrySet()) {
            if (!processed.contains(declaration.getValue())) continue;
            String fqn = declaration.getKey();
            for (CodeDependency dep : repository.getDependenciesTo(conn, wsPath,
                    Resolver.getSimpleClassName(fqn), Resolver.getPackageFromImport(fqn))) {
                if (dep.isExternal()) reresolve.add(dep.sourceFile());
            }
        }

        // The same, for languages that resolve by module path instead of FQN: TypeScript
        // declares no FQN identities (its files reach the resolver via the path index), and its
        // rows record the specifier's last segment as the target class.
        for (Map.Entry<String, String> module : tsPathIndex.entrySet()) {
            if (!processed.contains(module.getValue())) continue;
            String stem = module.getKey();
            int lastSlash = stem.lastIndexOf('/');
            String targetClass = lastSlash >= 0 ? stem.substring(lastSlash + 1) : stem;
            for (CodeDependency dep : repository.getDependenciesTo(conn, wsPath, targetClass, "")) {
                if (dep.isExternal()) reresolve.add(dep.sourceFile());
            }
        }

        reresolve.removeAll(processed);
        for (String relPath : reresolve) {
            Path fullPath = workspaceRoot.resolve(relPath);
            if (!Files.exists(fullPath)) continue; // deleted as well -- its own pass cleaned it up
            LanguageExtractor lang = extractorFor(fullPath);
            if (lang == null) continue;

            filesProcessed++;
            repository.deleteDependenciesForFile(conn, wsPath, relPath);
            persistChangedFile(lang, workspaceRoot, fullPath,
                    resolver, packages, conn, wsPath, relPath, now, rows);
        }

        int crossLinks = updateCrossFormatLinks(workspaceRoot, conn, wsPath,
                changedFiles, javaFiles, now);

        long elapsed = System.currentTimeMillis() - start;
        return new CodeGraphStats(filesProcessed, rows.total(), crossLinks,
                packages.size(), rows.external(), elapsed, Instant.now());
    }

    /**
     * Brings {@code cross_format_links} in step with the changed files, the way the dependency
     * rows above are (#465).
     *
     * <p>A link dies with either endpoint, so both directions are handled: a changed or deleted
     * {@code .sql} invalidates every link it sourced, and a changed or deleted {@code .java}
     * invalidates every link that targeted it. Re-linking only the changed {@code .sql} files
     * would leave the counterpart hole -- a Java file added later would never be linked to a
     * migration that never changed again -- which is the #459 staleness class in this table.
     *
     * <p>Every Java file is read at most once per run and its content reused across all SQL
     * files, rather than re-read once per SQL file as the full path does.
     *
     * @return the number of link rows persisted by this run
     */
    private int updateCrossFormatLinks(Path workspaceRoot, Connection conn, String wsPath,
                                        Set<Path> changedFiles, List<Path> javaFiles, long now)
            throws SQLException, IOException {
        List<String> changedSources = new ArrayList<>();
        List<String> changedJava = new ArrayList<>();
        Set<String> invalidated = new LinkedHashSet<>();

        for (Path changedFile : changedFiles) {
            Path fullPath = changedFile.isAbsolute() ? changedFile : workspaceRoot.resolve(changedFile);
            String relPath = workspaceRoot.relativize(fullPath).toString();
            String name = fullPath.getFileName().toString();

            boolean isCrossFormatSource = isCrossFormatSourceFile(relPath) && !CrossFormatLinker.isTestPath(relPath);
            boolean isJava = name.endsWith(".java") && !CrossFormatLinker.isTestPath(relPath);
            if (!isCrossFormatSource && !isJava) continue;

            invalidated.add(relPath);
            if (!Files.exists(fullPath)) continue; // deleted: drop its rows, nothing to re-link
            if (isCrossFormatSource) changedSources.add(relPath); else changedJava.add(relPath);
        }

        if (invalidated.isEmpty()) return 0;
        for (String relPath : invalidated) {
            repository.deleteCrossFormatLinksForFile(conn, wsPath, relPath);
        }

        // The entities declared by every cross-format source in the workspace: a changed Java
        // file may reference any of them, including one whose source file has not been touched
        // since the last full extract.
        Map<String, CrossFormatSource> sourcesByFile = collectCrossFormatSources(workspaceRoot);

        // (source, targetJava) -> the entity that matched, deduplicated: one link per pair,
        // matching the linker, which stops at the first entity a file references.
        Map<List<String>, CrossFormatMatch> matched = new LinkedHashMap<>();
        JavaContentCache javaContent = new JavaContentCache(workspaceRoot);

        // Changed source file: re-link against every Java file in the workspace.
        if (!changedSources.isEmpty()) {
            for (Path javaFile : javaFiles) {
                String javaRel = workspaceRoot.relativize(javaFile).toString();
                if (CrossFormatLinker.isTestPath(javaRel)) continue;
                for (String sourceRel : changedSources) {
                    CrossFormatSource source = sourcesByFile.get(sourceRel);
                    if (source != null) {
                        matchEntities(matched, javaContent, javaRel, sourceRel, source);
                    }
                }
            }
        }

        // Changed .java: re-link against every cross-format source in the workspace.
        for (String javaRel : changedJava) {
            for (Map.Entry<String, CrossFormatSource> source : sourcesByFile.entrySet()) {
                matchEntities(matched, javaContent, javaRel, source.getKey(), source.getValue());
            }
        }

        if (matched.isEmpty()) return 0;
        List<CrossFormatLinkRecord> records = new ArrayList<>(matched.size());
        for (Map.Entry<List<String>, CrossFormatMatch> link : matched.entrySet()) {
            records.add(new CrossFormatLinkRecord(wsPath, link.getKey().get(0),
                    link.getKey().get(1), link.getValue().linkType(),
                    link.getValue().entityName(), now));
        }
        return repository.batchInsertCrossFormatLinks(conn, records, 1000);
    }

    /**
     * Which of {@link CrossFormatLinker}'s two link directions a file belongs to, and the
     * {@code link_type} persisted for that direction.
     *
     * <p>This carries the persisted type string and nothing else. Entity extraction and the
     * reference test stay in {@link CrossFormatLinker} -- {@code extractTableNames} /
     * {@code extractConfigKeys} and {@code referencesTable} / {@code referencesConfigKey} -- and
     * the callers below dispatch on the kind to choose between them.
     *
     * <p>Note that for SQL this string still differs from the one {@code relate} prints: the
     * linker emits {@code "table"} while {@code cross_format_links} stores
     * {@code "table-reference"}, the value documented in
     * {@code docs/architecture/CODE-KNOWLEDGE-GRAPH-DESIGN.md}. That predates #464 and is not
     * settled here.
     */
    private enum CrossFormatKind {
        SQL("table-reference"),
        YAML("config-key");

        private final String linkType;

        CrossFormatKind(String linkType) {
            this.linkType = linkType;
        }

        String linkType() {
            return linkType;
        }

        /**
         * The kind that claims this path, or {@code null} if none does.
         *
         * <p>Matched case-insensitively, as {@link CrossFormatLinker#isReadableTextFile} matches
         * extensions: a {@code CONFIG.YAML} that clears the readability gate and fails this one
         * would be admitted as readable and then never read.
         *
         * <p>Takes the workspace-relative path, not the bare file name: since #506 a YAML file
         * is a cross-format source only when it is <em>configuration</em>, and
         * {@link CrossFormatLinker#isConfigYaml} decides that from the directory it sits in as
         * well as its name.
         */
        static CrossFormatKind of(String relativePath) {
            String path = relativePath.toLowerCase(java.util.Locale.ROOT);
            if (path.endsWith(".sql")) return SQL;
            if (CrossFormatLinker.isConfigYaml(relativePath)) return YAML;
            return null;
        }
    }

    /** A cross-format source file and the entities it declares -- tables, or config keys. */
    private record CrossFormatSource(CrossFormatKind kind, List<String> entities) {}

    /** The entity that justified a link, and the type it is persisted under. */
    private record CrossFormatMatch(String entityName, String linkType) {}

    /**
     * Reads every Java file at most once per run and keeps both the raw content config keys are
     * matched against and the lower-cased content table names are matched against.
     */
    private static final class JavaContentCache {
        private final Path workspaceRoot;
        private final Map<String, String> raw = new HashMap<>();
        private final Map<String, String> lower = new HashMap<>();

        JavaContentCache(Path workspaceRoot) {
            this.workspaceRoot = workspaceRoot;
        }

        String raw(String javaRel) {
            return raw.computeIfAbsent(javaRel, rel -> {
                Path p = workspaceRoot.resolve(rel);
                if (!Files.exists(p) || !CrossFormatLinker.isReadableTextFile(p)) return "";
                try {
                    return Files.readString(p);
                } catch (IOException e) {
                    LOG.fine("Cross-format link extraction failed for " + p + ": " + e.getMessage());
                    return "";
                }
            });
        }

        String lower(String javaRel) {
            return lower.computeIfAbsent(javaRel,
                    rel -> raw(rel).toLowerCase(java.util.Locale.ROOT));
        }
    }

    /**
     * Every cross-format source in the workspace, with the entities it declares. Sources that
     * declare nothing are left out: they can produce no link.
     */
    private Map<String, CrossFormatSource> collectCrossFormatSources(Path workspaceRoot)
            throws IOException {
        Map<String, CrossFormatSource> sources = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(workspaceRoot)) {
            for (Path file : walk
                    .filter(Files::isRegularFile)
                    .filter(p -> isCrossFormatSourceFile(workspaceRoot.relativize(p).toString()))
                    .filter(p -> !p.toString().contains("/."))
                    .filter(p -> !isBuildArtifact(workspaceRoot, p))
                    .filter(p -> !CrossFormatLinker.isTestPath(workspaceRoot.relativize(p).toString()))
                    .toList()) {
                String relPath = workspaceRoot.relativize(file).toString();
                CrossFormatKind kind = CrossFormatKind.of(relPath);
                if (kind == null) continue;
                SearchResult result = crossFormatSearchResult(file, relPath, kind);
                List<String> entities = kind == CrossFormatKind.SQL
                        ? crossFormatLinker.extractTableNames(result, workspaceRoot)
                        : crossFormatLinker.extractConfigKeys(result, workspaceRoot);
                if (!entities.isEmpty()) {
                    sources.put(relPath, new CrossFormatSource(kind, entities));
                }
            }
        }
        return sources;
    }

    /** Records a link if the Java file references any entity of the cross-format source. */
    private void matchEntities(Map<List<String>, CrossFormatMatch> matched,
                               JavaContentCache javaContent, String javaRel, String sourceRel,
                               CrossFormatSource source) {
        List<String> pair = List.of(sourceRel, javaRel);
        if (matched.containsKey(pair)) return;

        String content = source.kind() == CrossFormatKind.SQL
                ? javaContent.lower(javaRel)
                : javaContent.raw(javaRel);
        if (content.isEmpty()) return;

        for (String entity : source.entities()) {
            boolean references = source.kind() == CrossFormatKind.SQL
                    ? CrossFormatLinker.referencesTable(content, entity)
                    : CrossFormatLinker.referencesConfigKey(content, entity);
            if (references) {
                matched.put(pair, new CrossFormatMatch(entity, source.kind().linkType()));
                return;
            }
        }
    }

    /**
     * Whether this file feeds cross-format linking rather than the language seam.
     *
     * <p>No {@link LanguageExtractor} claims a migration or a config file, so
     * {@link #isSourceFile} rejects them -- yet a {@code .sql} or a YAML config that appears or
     * disappears changes {@code cross_format_links}, and has to reach {@link #incrementalUpdate}
     * to be linked or cleaned up (#465, #464). Callers that decide what the incremental path
     * gets to see must admit these alongside source files.
     *
     * <p>Takes the workspace-relative path. A YAML file qualifies only when
     * {@link CrossFormatLinker#isConfigYaml} recognizes it as configuration (#506), and that
     * rule reads the directory as well as the file name.
     *
     * <p>Static because it reads only its argument (#485): a caller that needs the gate does not
     * need an extractor.
     */
    public static boolean isCrossFormatSourceFile(String path) {
        return CrossFormatKind.of(path) != null;
    }

    /** A minimal {@link SearchResult} for a cross-format source, as the linker's API expects. */
    private SearchResult crossFormatSearchResult(Path file, String relPath, CrossFormatKind kind)
            throws IOException {
        return new SearchResult(file, relPath, 1.0f, file.getFileName().toString(),
                kind.name(), null, "", "", "", Files.size(file));
    }

    /**
     * Returns the repository for direct queries.
     */
    public CodeGraphRepository getRepository() {
        return repository;
    }

    /**
     * Whether any registered language claims {@code path} by extension (#466). The single
     * source of truth for "is this a code-graph file?" -- callers that keep their own
     * extension list go stale the moment a language is registered.
     *
     * <p>Static because it reads only {@link #REGISTRY} and its argument (#485), like the
     * other predicates here -- a caller that needs the gate does not need an extractor.
     *
     * @param path a file path or name (only the suffix is inspected)
     */
    public static boolean isSourceFile(String path) {
        for (LanguageExtractor lang : REGISTRY) {
            for (Ext ext : lang.extensions()) {
                if (ext.matches(path)) return true;
            }
        }
        return false;
    }

    /**
     * The source files every registered language claims under {@code workspaceRoot}, keyed by
     * {@link LanguageExtractor#displayName()} in registry order (#466).
     *
     * <p>Callers that need a file set -- the CLI's {@code --incremental} changed set and its
     * {@code --dry-run} counts -- must use this rather than walking for extensions themselves:
     * a hardcoded per-language walk silently drops any language it forgets, leaving that
     * language's graph stale (ADR-0001 gap #6), and misses each language's own exclusions
     * (e.g. TypeScript {@code .d.ts} files) and the shared {@link ExclusionRules} that
     * {@code --include-archives} feeds. Registering a language is therefore enough to have it
     * discovered everywhere.
     *
     * @param workspaceRoot root of the workspace to scan
     * @return display name to that language's files (empty list when a language has none)
     */
    public Map<String, List<Path>> sourceFilesByLanguage(Path workspaceRoot) {
        ExclusionRules excl = new ExclusionRules(includeArchives);
        Map<String, List<Path>> byLanguage = new LinkedHashMap<>();
        for (LanguageExtractor lang : REGISTRY) {
            byLanguage.put(lang.displayName(), lang.findFiles(workspaceRoot, excl));
        }
        return byLanguage;
    }

    /**
     * Returns the registered {@link LanguageExtractor} that claims {@code file} by extension,
     * or {@code null} if no language does. Drives the incremental changed-file dispatch so a
     * new language is handled automatically once it is in {@link #REGISTRY}.
     */
    LanguageExtractor extractorFor(Path file) { // package-private for CodeGraphExtractorTest (#507)
        String name = file.getFileName().toString();
        for (LanguageExtractor lang : REGISTRY) {
            for (Ext ext : lang.extensions()) {
                if (ext.matches(name)) return lang;
            }
        }
        return null;
    }

    /**
     * Counts the {@code code_dependencies} rows a run persists, not the upsert attempts (#469).
     *
     * <p>The table is {@code UNIQUE(workspace_path, source_file, target_class, target_package)}
     * (V13__code_knowledge_graph.sql) and {@link CodeGraphRepository#upsertDependency} issues
     * {@code INSERT OR REPLACE}, so two edges agreeing on those columns collapse into one row
     * with the last write winning (e.g. the TypeScript specifiers {@code ./bar} and
     * {@code ./bar.js}). Keying on that same tuple -- and letting the last write win for
     * {@code is_external} -- makes the stats agree with
     * {@link CodeGraphRepository#countDependencies}, which {@code code-graph extract --stats}
     * prints. {@code workspace_path} is omitted from the key: it is constant within a run.
     */
    private static final class PersistedRows {
        /** The table's unique key, minus the run-constant {@code workspace_path}. */
        private record RowKey(String sourceFile, String targetClass, String targetPackage) {}

        private final Map<RowKey, Boolean> externalByKey = new HashMap<>();

        void record(CodeDependency dep) {
            externalByKey.put(
                    new RowKey(dep.sourceFile(), dep.targetClass(), dep.targetPackage()),
                    dep.isExternal());
        }

        int total() {
            return externalByKey.size();
        }

        int external() {
            return (int) externalByKey.values().stream().filter(Boolean::booleanValue).count();
        }
    }

    /**
     * Pass 1 for a language (always full): reads each file, registers its declared
     * FQN -> relative-path entries in {@code classToFile}, and merges any per-language
     * package-fallback entries into {@code packageFunctionFiles}. Returns the per-file
     * work list (file + declarations) for pass 2. Language-agnostic: the fallback merge
     * is driven by {@link LanguageExtractor#packageFallbackFiles} (empty for languages
     * that need none). Mirrors the former index builders, including the filename-stem
     * fallback for an unreadable file.
     *
     * @param packages if non-null, each declared package is added here (stats)
     */
    private List<Map.Entry<Path, List<Declaration>>> registerDeclarations(
            LanguageExtractor lang, Path root, List<Path> files,
            Map<String, String> classToFile, Map<String, List<String>> packageFunctionFiles,
            Map<String, String> tsPathIndex, Set<String> packages) {
        List<Map.Entry<Path, List<Declaration>>> work = new ArrayList<>();
        for (Path f : files) {
            String rel = root.relativize(f).toString();
            try {
                String content = FileUtils.readPreview(f, 50_000);
                List<Declaration> decls = lang.declarations(f, content);
                for (Declaration d : decls) {
                    if (d.key() instanceof ResolutionKey.FqnKey fk) {
                        classToFile.put(fk.fqn(), rel);
                        if (packages != null) {
                            String pkg = Resolver.getPackageFromImport(fk.fqn());
                            if (!pkg.isEmpty()) packages.add(pkg);
                        }
                    }
                }
                lang.packageFallbackFiles(f, content, decls).forEach((pkg, pfiles) -> {
                    List<String> bucket = packageFunctionFiles.computeIfAbsent(pkg, k -> new ArrayList<>());
                    for (Path pf : pfiles) bucket.add(root.relativize(pf).toString());
                });
                tsPathIndex.putAll(lang.pathIndex(root, f, content));
                work.add(Map.entry(f, decls));
            } catch (IOException e) {
                // Fallback (as the former index builders did): key on the filename stem.
                String n = f.getFileName().toString();
                int dot = n.lastIndexOf('.');
                classToFile.put(dot > 0 ? n.substring(0, dot) : n, rel);
            }
        }
        return work;
    }

    /**
     * Pass 2 for a language (scoped to {@code work}; full when non-incremental): emits each
     * file's edges, resolves each target against the shared {@code resolver}, and persists a
     * {@code code_dependencies} row. Each persisted row is recorded in {@code rows} so the
     * run's stats report surviving rows rather than upsert attempts (#469).
     */
    private void persistEdges(LanguageExtractor lang, Path root,
            List<Map.Entry<Path, List<Declaration>>> work, Resolver resolver,
            Connection conn, String wsPath, long now, PersistedRows rows) throws SQLException {
        for (Map.Entry<Path, List<Declaration>> w : work) {
            Path f = w.getKey();
            String relPath = root.relativize(f).toString();
            try {
                String content = FileUtils.readPreview(f, 50_000);
                String repoName = detectRepoName(root, f);
                for (RawEdge edge : lang.edges(f, content, w.getValue())) {
                    String targetFile = resolver.resolve(edge.to(), relPath);
                    boolean isExternal = (targetFile == null);
                    CodeDependency dep = new CodeDependency(
                            wsPath, repoName, relPath, edge.sourceClass(), edge.sourcePackage(),
                            targetFile, edge.targetClass(), edge.targetPackage(),
                            edge.dependencyType(), isExternal, now);
                    repository.upsertDependency(conn, dep);
                    rows.record(dep);
                }
            } catch (IOException e) {
                LOG.fine("Skipping unreadable file: " + f + ": " + e.getMessage());
            }
        }
    }

    /**
     * Incremental pass 2 for a single changed file: derives the file's declared packages
     * (stats) and persists its edges (targets resolved against the full {@code resolver}).
     * The caller has already deleted the file's old rows. Persisted rows are recorded in
     * {@code rows} (#469).
     */
    private void persistChangedFile(LanguageExtractor lang, Path root, Path file,
            Resolver resolver, Set<String> packages, Connection conn, String wsPath,
            String relPath, long now, PersistedRows rows) throws SQLException {
        try {
            String content = FileUtils.readPreview(file, 50_000);
            String repoName = detectRepoName(root, file);
            List<Declaration> decls = lang.declarations(file, content);
            for (Declaration d : decls) {
                if (d.key() instanceof ResolutionKey.FqnKey fk) {
                    String pkg = Resolver.getPackageFromImport(fk.fqn());
                    if (!pkg.isEmpty()) packages.add(pkg);
                }
            }
            for (RawEdge edge : lang.edges(file, content, decls)) {
                String targetFile = resolver.resolve(edge.to(), relPath);
                boolean isExternal = (targetFile == null);
                CodeDependency dep = new CodeDependency(
                        wsPath, repoName, relPath, edge.sourceClass(), edge.sourcePackage(),
                        targetFile, edge.targetClass(), edge.targetPackage(),
                        edge.dependencyType(), isExternal, now);
                repository.upsertDependency(conn, dep);
                rows.record(dep);
            }
        } catch (IOException e) {
            LOG.fine("Skipping unreadable file: " + file + ": " + e.getMessage());
        }
    }

    // -----------------------------------------------------------------------
    // Extraction helpers
    // -----------------------------------------------------------------------

    /**
     * Detects the repository name for a file in a multi-repo workspace.
     *
     * <p>If the workspace root itself is a single repo (has pom.xml/build.gradle at root,
     * or the first path component is "src"), returns empty string. Otherwise, returns
     * the first path component relative to workspace root (e.g., "Quadim-Skill-Service"
     * from "Quadim-Skill-Service/src/main/java/...").
     *
     * @param workspaceRoot workspace root path
     * @param javaFile      the Java source file (absolute path)
     * @return repo name, or empty string for single-repo workspaces
     */
    String detectRepoName(Path workspaceRoot, Path javaFile) {
        Path rel = workspaceRoot.relativize(javaFile);
        if (rel.getNameCount() <= 1) {
            return ""; // File directly under workspace root
        }
        String firstComponent = rel.getName(0).toString();
        // If the first component is "src" or a build dir, this is a single-repo workspace
        if ("src".equals(firstComponent) || "main".equals(firstComponent)
                || "test".equals(firstComponent) || "java".equals(firstComponent)) {
            return "";
        }
        // Check if the workspace root itself has a build file (single-repo)
        if (Files.exists(workspaceRoot.resolve("pom.xml"))
                || Files.exists(workspaceRoot.resolve("build.gradle"))
                || Files.exists(workspaceRoot.resolve("build.gradle.kts"))) {
            return "";
        }
        return firstComponent;
    }

    /**
     * Returns true if the given path is inside a build artifact directory
     * (target/, build/, out/) relative to the workspace root.
     */
    public static boolean isBuildArtifact(Path workspaceRoot, Path file) {
        Path rel = workspaceRoot.relativize(file);
        for (Path component : rel) {
            String name = component.toString();
            if ("target".equals(name) || "build".equals(name) || "out".equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true if the given path is inside an archive, vendor, or
     * node_modules directory. These directories typically contain old
     * or vendored copies of code that inflate the code graph with
     * duplicate packages and false circular dependencies (#279).
     *
     * @param workspaceRoot workspace root directory
     * @param file          the file to check (absolute path)
     * @return true if the file is inside an archive directory
     */
    public static boolean isArchiveDirectory(Path workspaceRoot, Path file) {
        Path rel = workspaceRoot.relativize(file);
        for (Path component : rel) {
            if (ARCHIVE_DIR_NAMES.contains(component.toString())) {
                return true;
            }
        }
        return false;
    }

    private int extractCrossFormatLinks(Path workspaceRoot, Connection conn,
                                         List<Path> javaFiles,
                                         long now) throws IOException, SQLException {
        String wsPath = workspaceRoot.toString();
        List<CrossFormatLinkRecord> allRecords = new ArrayList<>();

        // Find every cross-format source: migrations and config files alike (#464)
        try (Stream<Path> walk = Files.walk(workspaceRoot)) {
            List<Path> sourceFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> isCrossFormatSourceFile(workspaceRoot.relativize(p).toString()))
                    .filter(p -> !p.toString().contains("/."))
                    .filter(p -> !isBuildArtifact(workspaceRoot, p))
                    .filter(p -> !CrossFormatLinker.isTestPath(workspaceRoot.relativize(p).toString()))
                    .toList();

            // Pre-build Java SearchResult list (shared across all source files)
            List<SearchResult> javaResults = new ArrayList<>();
            for (Path jf : javaFiles) {
                String jRelPath = workspaceRoot.relativize(jf).toString();
                javaResults.add(new SearchResult(
                        jf, jRelPath, 1.0f, jf.getFileName().toString(),
                        "CODE", "Java", "", "", "", Files.size(jf)));
            }

            for (Path sourceFile : sourceFiles) {
                String relPath = workspaceRoot.relativize(sourceFile).toString();
                CrossFormatKind kind = CrossFormatKind.of(relPath);
                if (kind == null) continue;
                SearchResult sourceResult = crossFormatSearchResult(sourceFile, relPath, kind);

                try {
                    List<CrossFormatLinker.CrossFormatLink> links =
                            kind == CrossFormatKind.SQL
                                    ? crossFormatLinker.findSqlToJavaLinks(
                                            sourceResult, javaResults, workspaceRoot)
                                    : crossFormatLinker.findYamlToJavaLinks(
                                            sourceResult, javaResults, workspaceRoot);
                    for (CrossFormatLinker.CrossFormatLink link : links) {
                        allRecords.add(new CrossFormatLinkRecord(
                                wsPath, relPath, link.targetPath(),
                                kind.linkType(), link.entityName(), now));
                    }
                } catch (IOException e) {
                    LOG.fine("Cross-format link extraction failed for " + sourceFile + ": " + e.getMessage());
                }
            }
        }

        // Batch-insert all cross-format links (1000 per transaction)
        if (!allRecords.isEmpty()) {
            return repository.batchInsertCrossFormatLinks(conn, allRecords, 1000);
        }
        return 0;
    }

}
