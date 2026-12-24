package io.exoreaction.synthesis.config;

import io.exoreaction.synthesis.core.Ecosystem;
import io.exoreaction.synthesis.core.EcosystemDetector;
import io.exoreaction.synthesis.core.SmartExclusions;
import io.exoreaction.synthesis.workspace.WorkspaceMetadata;
import io.exoreaction.synthesis.workspace.WorkspaceType;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Root configuration for a Synthesis workspace.
 * Loaded from synthesis-config.yaml in the workspace root or .synthesis/ directory.
 *
 * <p>Design: Uses plain Java classes (not records) for SnakeYAML compatibility.
 * SnakeYAML requires no-arg constructors and setter methods for deserialization.
 * Values are validated after loading via {@link ConfigLoader#validate}.
 */
public class SynthesisConfig {

    private WorkspaceConfig workspace = new WorkspaceConfig();
    private SearchConfig search = new SearchConfig();
    private AiConfig ai = new AiConfig();
    private ScanConfig scan = new ScanConfig();
    private TrackingConfig tracking = new TrackingConfig();
    private ChangelogConfig changelog = new ChangelogConfig();
    private List<SubWorkspaceConfig> subWorkspaces = new ArrayList<>();
    private StagingConfig staging = new StagingConfig();
    private RoutingConfig routing = new RoutingConfig();
    private ReportConfig report = new ReportConfig();
    private NotionConfig notion = new NotionConfig();
    private ConfluenceConfig confluence = new ConfluenceConfig();
    private JiraConfig jira = new JiraConfig();

    public WorkspaceConfig getWorkspace() { return workspace; }
    public void setWorkspace(WorkspaceConfig workspace) { this.workspace = workspace; }

    public SearchConfig getSearch() { return search; }
    public void setSearch(SearchConfig search) { this.search = search; }

    public AiConfig getAi() { return ai; }
    public void setAi(AiConfig ai) { this.ai = ai; }

    public ScanConfig getScan() { return scan; }
    public void setScan(ScanConfig scan) { this.scan = scan; }

    public TrackingConfig getTracking() { return tracking; }
    public void setTracking(TrackingConfig tracking) { this.tracking = tracking; }

    public ChangelogConfig getChangelog() { return changelog; }
    public void setChangelog(ChangelogConfig changelog) { this.changelog = changelog; }

    public List<SubWorkspaceConfig> getSubWorkspaces() { return subWorkspaces; }
    public void setSubWorkspaces(List<SubWorkspaceConfig> subWorkspaces) {
        this.subWorkspaces = subWorkspaces != null ? subWorkspaces : new ArrayList<>();
    }

    public StagingConfig getStaging() { return staging; }
    public void setStaging(StagingConfig staging) { this.staging = staging; }

    public RoutingConfig getRouting() { return routing; }
    public void setRouting(RoutingConfig routing) { this.routing = routing != null ? routing : new RoutingConfig(); }

    public ReportConfig getReport() { return report; }
    public void setReport(ReportConfig report) { this.report = report != null ? report : new ReportConfig(); }

    public NotionConfig getNotion() { return notion; }
    public void setNotion(NotionConfig notion) { this.notion = notion != null ? notion : new NotionConfig(); }

    public ConfluenceConfig getConfluence() { return confluence; }
    public void setConfluence(ConfluenceConfig confluence) {
        this.confluence = confluence != null ? confluence : new ConfluenceConfig();
    }

    public JiraConfig getJira() { return jira; }
    public void setJira(JiraConfig jira) { this.jira = jira != null ? jira : new JiraConfig(); }

    /**
     * Workspace identity and structure configuration.
     */
    public static class WorkspaceConfig {
        private String name = "";
        private String type = "general";
        private String description = "";
        private WorkspaceMetadata metadata = new WorkspaceMetadata();
        /**
         * Cross-company link policy for knowledge-graph edges.
         * Values: {@code never} | {@code explicit_only} (default) | {@code allow_all}
         */
        private String crossCompanyLinks = "explicit_only";

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }

        public String getType() { return type; }
        public void setType(String type) { this.type = type; }

        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }

        public WorkspaceMetadata getMetadata() { return metadata; }
        public void setMetadata(WorkspaceMetadata metadata) { this.metadata = metadata; }

        public String getCrossCompanyLinks() { return crossCompanyLinks; }
        public void setCrossCompanyLinks(String crossCompanyLinks) {
            this.crossCompanyLinks = crossCompanyLinks != null ? crossCompanyLinks : "explicit_only";
        }

        /**
         * Returns the resolved workspace type, preferring metadata.category
         * over the legacy type field.
         */
        public WorkspaceType getWorkspaceType() {
            if (metadata != null && metadata.getCategory() != null
                    && !metadata.getCategory().isBlank()
                    && !"mixed".equals(metadata.getCategory())) {
                return WorkspaceType.fromConfigValue(metadata.getCategory());
            }
            return WorkspaceType.fromConfigValue(type);
        }
    }

    /**
     * Search index configuration.
     */
    public static class SearchConfig {
        private int maxResults = 20;
        private int previewLength = 200;
        private int contentPreviewBytes = 10240; // 10 KB content indexed per file

        public int getMaxResults() { return maxResults; }
        public void setMaxResults(int maxResults) { this.maxResults = maxResults; }

        public int getPreviewLength() { return previewLength; }
        public void setPreviewLength(int previewLength) { this.previewLength = previewLength; }

        public int getContentPreviewBytes() { return contentPreviewBytes; }
        public void setContentPreviewBytes(int contentPreviewBytes) { this.contentPreviewBytes = contentPreviewBytes; }
    }

    /**
     * AI provider configuration (optional -- Synthesis works without AI).
     */
    public static class AiConfig {
        private boolean enabled = false;
        /** Provider: "anthropic" (default), "openai", "deepseek" (OpenAI-compatible), or "cli". */
        private String provider = "anthropic";
        /** Endpoint override for OpenAI-compatible servers (null = provider default). */
        private String endpoint = null;
        private String apiKey = null;  // Falls back to the provider's env var if null
        private String model = "claude-sonnet-4-5-20250929";
        private boolean readmeGeneration = true;
        private boolean contentSummary = false;
        private int maxTokens = 1024;
        private VisionConfig vision = new VisionConfig();
        /** Provider "cli": argv of the AI CLI; the prompt is written to stdin. */
        private List<String> command = List.of();
        /** Provider "cli": seconds before the CLI process is killed. */
        private int timeoutSeconds = 300;
        /** Provider "cli": working directory of the CLI process (default: neutral temp dir). */
        private String workingDirectory;
        /** ask: bytes read from the start of each matched file into the prompt context. */
        private int contextBytesPerFile = 4096;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        public String getProvider() { return provider; }
        public void setProvider(String provider) {
            this.provider = provider != null && !provider.isBlank() ? provider : "anthropic";
        }

        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String endpoint) { this.endpoint = endpoint; }

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }

        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }

        public boolean isReadmeGeneration() { return readmeGeneration; }
        public void setReadmeGeneration(boolean readmeGeneration) { this.readmeGeneration = readmeGeneration; }

        public boolean isContentSummary() { return contentSummary; }
        public void setContentSummary(boolean contentSummary) { this.contentSummary = contentSummary; }

        public int getMaxTokens() { return maxTokens; }
        public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }

        public VisionConfig getVision() { return vision; }
        public void setVision(VisionConfig vision) { this.vision = vision; }

        public List<String> getCommand() { return command; }
        public void setCommand(List<String> command) { this.command = command != null ? command : List.of(); }

        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }

        public String getWorkingDirectory() { return workingDirectory; }
        public void setWorkingDirectory(String workingDirectory) { this.workingDirectory = workingDirectory; }

        public int getContextBytesPerFile() { return contextBytesPerFile; }
        public void setContextBytesPerFile(int contextBytesPerFile) {
            this.contextBytesPerFile = contextBytesPerFile > 0 ? contextBytesPerFile : 4096;
        }
    }

    /**
     * Vision AI configuration for image analysis.
     * Vision is enabled by default when AI is enabled (opt-out with --no-vision).
     */
    public static class VisionConfig {
        /** Vision is enabled by default -- use --no-vision to disable. */
        private boolean enabled = true;
        /** Estimated cost per image analysis in USD. */
        private double costPerImageUsd = 0.02;
        /** Maximum image file size to analyze (default: 20 MB). */
        private long maxImageSizeBytes = 20 * 1024 * 1024;
        /** Whether to require confirmation before vision analysis. */
        private boolean confirmBeforeScan = true;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        public double getCostPerImageUsd() { return costPerImageUsd; }
        public void setCostPerImageUsd(double costPerImageUsd) { this.costPerImageUsd = costPerImageUsd; }

        public long getMaxImageSizeBytes() { return maxImageSizeBytes; }
        public void setMaxImageSizeBytes(long maxImageSizeBytes) { this.maxImageSizeBytes = maxImageSizeBytes; }

        public boolean isConfirmBeforeScan() { return confirmBeforeScan; }
        public void setConfirmBeforeScan(boolean confirmBeforeScan) { this.confirmBeforeScan = confirmBeforeScan; }
    }

    /**
     * Scan behavior configuration.
     */
    public static class ScanConfig {
        private List<String> includePatterns = List.of(
                "**/*.md", "**/*.java", "**/*.py", "**/*.js", "**/*.ts",
                "**/*.yaml", "**/*.yml", "**/*.json", "**/*.sh",
                "**/*.xml", "**/*.toml", "**/*.cfg", "**/*.properties",
                "**/*.go", "**/*.rs", "**/*.rb", "**/*.kt", "**/*.scala",
                "**/*.sql", "**/*.html", "**/*.css",
                "**/*.txt", "**/*.pdf",
                // Media files (analyzed for metadata, searchable via descriptions)
                "**/*.png", "**/*.jpg", "**/*.jpeg", "**/*.gif", "**/*.bmp",
                "**/*.svg", "**/*.webp", "**/*.tiff", "**/*.tif",
                "**/*.mp4", "**/*.avi", "**/*.mov", "**/*.mkv", "**/*.webm",
                "**/*.mp3", "**/*.wav", "**/*.flac", "**/*.ogg", "**/*.aac"
        );
        private List<String> excludePatterns = List.of();
        private boolean useSmartDefaults = true;
        private boolean computeHashes = true;
        private long maxFileSizeBytes = 10 * 1024 * 1024; // 10 MB

        public List<String> getIncludePatterns() { return includePatterns; }
        public void setIncludePatterns(List<String> includePatterns) { this.includePatterns = includePatterns; }

        public List<String> getExcludePatterns() { return excludePatterns; }
        public void setExcludePatterns(List<String> excludePatterns) { this.excludePatterns = excludePatterns; }

        public boolean isUseSmartDefaults() { return useSmartDefaults; }
        public void setUseSmartDefaults(boolean useSmartDefaults) { this.useSmartDefaults = useSmartDefaults; }

        public boolean isComputeHashes() { return computeHashes; }
        public void setComputeHashes(boolean computeHashes) { this.computeHashes = computeHashes; }

        public long getMaxFileSizeBytes() { return maxFileSizeBytes; }
        public void setMaxFileSizeBytes(long maxFileSizeBytes) { this.maxFileSizeBytes = maxFileSizeBytes; }

        /**
         * Returns the effective exclude patterns to use for scanning.
         * If useSmartDefaults is true, merges universal patterns, ecosystem-specific patterns,
         * and user-specified patterns. Otherwise, returns only user-specified patterns.
         *
         * @param workspaceRoot the workspace root directory for ecosystem detection
         * @return list of effective exclude patterns
         */
        public List<String> getEffectiveExcludePatterns(Path workspaceRoot) {
            if (!useSmartDefaults) {
                return excludePatterns;
            }

            // Merge: UNIVERSAL + ecosystem patterns + user patterns
            Set<String> merged = new HashSet<>();
            merged.addAll(SmartExclusions.UNIVERSAL);

            // Add ecosystem-specific patterns
            Set<Ecosystem> ecosystems = EcosystemDetector.detect(workspaceRoot);
            for (Ecosystem ecosystem : ecosystems) {
                merged.addAll(ecosystem.getExclusionPatterns());
            }

            // Add user-specified patterns
            merged.addAll(excludePatterns);

            return new ArrayList<>(merged);
        }
    }

    /**
     * File movement tracking configuration (v1.3.0+).
     */
    public static class TrackingConfig {
        private boolean enabled = true;
        private int safetyPeriodDays = 7;
        private boolean autoDetect = true;
        private long watchCorrelationWindowMs = 60000;
        private int retentionDays = 90;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        public int getSafetyPeriodDays() { return safetyPeriodDays; }
        public void setSafetyPeriodDays(int safetyPeriodDays) { this.safetyPeriodDays = safetyPeriodDays; }

        public boolean isAutoDetect() { return autoDetect; }
        public void setAutoDetect(boolean autoDetect) { this.autoDetect = autoDetect; }

        public long getWatchCorrelationWindowMs() { return watchCorrelationWindowMs; }
        public void setWatchCorrelationWindowMs(long watchCorrelationWindowMs) {
            this.watchCorrelationWindowMs = watchCorrelationWindowMs;
        }

        public int getRetentionDays() { return retentionDays; }
        public void setRetentionDays(int retentionDays) { this.retentionDays = retentionDays; }
    }

    /**
     * Cross-workspace change reporting configuration (v1.3.0+).
     */
    public static class ChangelogConfig {
        private boolean enabled = true;
        private boolean autoSnapshot = true;
        private int snapshotIntervalHours = 6;
        private int retentionDays = 90;
        private SignificanceConfig significance = new SignificanceConfig();

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        public boolean isAutoSnapshot() { return autoSnapshot; }
        public void setAutoSnapshot(boolean autoSnapshot) { this.autoSnapshot = autoSnapshot; }

        public int getSnapshotIntervalHours() { return snapshotIntervalHours; }
        public void setSnapshotIntervalHours(int snapshotIntervalHours) {
            this.snapshotIntervalHours = snapshotIntervalHours;
        }

        public int getRetentionDays() { return retentionDays; }
        public void setRetentionDays(int retentionDays) { this.retentionDays = retentionDays; }

        public SignificanceConfig getSignificance() { return significance; }
        public void setSignificance(SignificanceConfig significance) { this.significance = significance; }

        /**
         * Significance classification configuration.
         */
        public static class SignificanceConfig {
            private List<String> noisePaths = List.of();
            private List<String> criticalPaths = List.of();
            private int massDeleteThreshold = 10;

            public List<String> getNoisePaths() { return noisePaths; }
            public void setNoisePaths(List<String> noisePaths) { this.noisePaths = noisePaths; }

            public List<String> getCriticalPaths() { return criticalPaths; }
            public void setCriticalPaths(List<String> criticalPaths) { this.criticalPaths = criticalPaths; }

            public int getMassDeleteThreshold() { return massDeleteThreshold; }
            public void setMassDeleteThreshold(int massDeleteThreshold) {
                this.massDeleteThreshold = massDeleteThreshold;
            }
        }
    }

    /**
     * Sub-workspace configuration for logical partitioning within a workspace (v1.4.0+).
     *
     * <p>A sub-workspace maps a directory prefix (relative path) to a named logical partition.
     * Files within that directory are tagged with the sub-workspace name in the index,
     * enabling scoped search, per-partition analytics, and organizational hierarchy.
     *
     * <p>Sub-workspaces support inheritance: scan/exclude overrides are merged with
     * the parent workspace's configuration. Unset fields fall back to parent defaults.
     *
     * <p>Example YAML:
     * <pre>
     * subWorkspaces:
     *   - name: "eXOReaction"
     *     path: "eXOReaction"
     *     description: "eXOReaction company files"
     *     tags:
     *       - "company"
     *       - "core"
     *     excludePatterns:
     *       - "**&#47;archive/**"
     * </pre>
     */
    /**
     * Maps a docs sub-directory to a corresponding source code workspace.
     * Used by {@code CrossWorkspaceResolver} to build cross-workspace edges
     * in the knowledge graph.
     *
     * <p>Example YAML:
     * <pre>
     *   clientRepos:
     *     - docs: eXOReaction/clients/Elprint
     *       src:  /src/elprint/
     * </pre>
     */
    public static class ClientRepoConfig {
        /** Relative docs path under the workspace root (e.g. {@code eXOReaction/clients/Elprint}). */
        private String docs = "";
        /** Absolute path to the source workspace (e.g. {@code /src/elprint/}). */
        private String src  = "";

        public ClientRepoConfig() {}

        public String getDocs() { return docs; }
        public void setDocs(String docs) { this.docs = docs != null ? docs : ""; }

        public String getSrc() { return src; }
        public void setSrc(String src) { this.src = src != null ? src : ""; }
    }

    public static class SubWorkspaceConfig {
        private String name = "";
        private String path = "";
        private String description = "";
        private String type = "general";
        private List<String> tags = new ArrayList<>();
        private List<String> codebases = new ArrayList<>();
        private List<String> includePatterns = null;
        private List<String> excludePatterns = null;
        /**
         * Absolute path to the primary source workspace for this sub-workspace
         * (e.g. {@code /src/exoreaction/}). Used for cross-workspace edges in the
         * knowledge graph. Empty string means no link declared.
         */
        private String srcPath = "";
        /**
         * Fine-grained client repository mappings within this sub-workspace.
         * Each entry maps a relative docs path to an absolute src workspace path.
         */
        private List<ClientRepoConfig> clientRepos = new ArrayList<>();

        public SubWorkspaceConfig() {}

        public SubWorkspaceConfig(String name, String path) {
            this.name = name;
            this.path = path;
        }

        /** Logical name for this sub-workspace (e.g., "eXOReaction", "Quadim"). */
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }

        /** Relative path prefix from workspace root (e.g., "eXOReaction" or "src/main"). */
        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }

        /** Human-readable description. */
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }

        /** Sub-workspace type: "general", "source-code", "documents", "staging". */
        public String getType() { return type; }
        public void setType(String type) { this.type = type; }

        /** Optional tags for classification and filtering. */
        public List<String> getTags() { return tags; }
        public void setTags(List<String> tags) { this.tags = tags != null ? tags : new ArrayList<>(); }

        /** Optional list of source workspace names associated with this sub-workspace. */
        public List<String> getCodebases() { return codebases; }
        public void setCodebases(List<String> codebases) {
            this.codebases = codebases != null ? codebases : new ArrayList<>();
        }

        /**
         * Include patterns override (null = inherit from parent).
         * If set, these patterns are used instead of the parent's include patterns
         * for files within this sub-workspace.
         */
        public List<String> getIncludePatterns() { return includePatterns; }
        public void setIncludePatterns(List<String> includePatterns) { this.includePatterns = includePatterns; }

        /**
         * Exclude patterns override (null = inherit from parent).
         * If set, these patterns are ADDED to the parent's exclude patterns.
         */
        public List<String> getExcludePatterns() { return excludePatterns; }
        public void setExcludePatterns(List<String> excludePatterns) { this.excludePatterns = excludePatterns; }

        /** Absolute src workspace path for this sub-workspace (empty = not declared). */
        public String getSrcPath() { return srcPath; }
        public void setSrcPath(String srcPath) { this.srcPath = srcPath != null ? srcPath : ""; }

        /** Fine-grained client repository mappings. */
        public List<ClientRepoConfig> getClientRepos() { return clientRepos; }
        public void setClientRepos(List<ClientRepoConfig> clientRepos) {
            this.clientRepos = clientRepos != null ? clientRepos : new ArrayList<>();
        }

        /**
         * Returns whether this sub-workspace is a staging type.
         */
        public boolean isStaging() {
            return "staging".equals(type);
        }

        @Override
        public String toString() {
            return "SubWorkspaceConfig{name='" + name + "', path='" + path + "'}";
        }
    }

    /**
     * Staging workspace configuration for incoming/temporary files (v1.4.0+).
     *
     * <p>Staging workspaces have special behavior:
     * <ul>
     *   <li>Time-based retention with configurable expiry</li>
     *   <li>Promotion workflow to move files to permanent sub-workspaces</li>
     *   <li>Auto-classification using organizational context</li>
     *   <li>Periodic cleanup of expired files</li>
     * </ul>
     */
    public static class StagingConfig {
        private boolean enabled = false;
        private int retentionDays = 30;
        private boolean autoClassify = true;
        private double classificationThreshold = 0.5;
        private boolean cleanupExpired = false;

        /** Whether staging functionality is enabled. */
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        /** Number of days to retain unclassified files before cleanup. */
        public int getRetentionDays() { return retentionDays; }
        public void setRetentionDays(int retentionDays) { this.retentionDays = retentionDays; }

        /** Whether to auto-classify incoming files using DownloadsClassifier. */
        public boolean isAutoClassify() { return autoClassify; }
        public void setAutoClassify(boolean autoClassify) { this.autoClassify = autoClassify; }

        /** Minimum confidence threshold for auto-classification. */
        public double getClassificationThreshold() { return classificationThreshold; }
        public void setClassificationThreshold(double classificationThreshold) {
            this.classificationThreshold = classificationThreshold;
        }

        /** Whether to automatically delete files that exceed retentionDays. */
        public boolean isCleanupExpired() { return cleanupExpired; }
        public void setCleanupExpired(boolean cleanupExpired) { this.cleanupExpired = cleanupExpired; }
    }

    /**
     * Configuration for routing staged files to permanent destinations (v1.9.0+).
     *
     * <p>Routing rules define glob patterns matched against filenames.
     * The first matching rule wins. Files with no match are left pending.
     *
     * <p>Example YAML:
     * <pre>
     * routing:
     *   copyCompanions: true
     *   rules:
     *     - name: "Synthesis perspectives"
     *       patterns: ["Synthesis_*.pdf", "Engineering_*.pdf"]
     *       destination: "/src/exoreaction/Synthesis/docs/visuals"
     *     - name: "Quadim materials"
     *       patterns: ["Quadim_*.pdf"]
     *       destination: "/home/totto/Documents/Quadim/media/presentations"
     * </pre>
     */
    public static class RoutingConfig {
        private boolean copyCompanions = true;
        private List<RoutingRule> rules = new ArrayList<>();

        /** Whether to also move companion .synthesis.md files alongside routed files. */
        public boolean isCopyCompanions() { return copyCompanions; }
        public void setCopyCompanions(boolean copyCompanions) { this.copyCompanions = copyCompanions; }

        public List<RoutingRule> getRules() { return rules; }
        public void setRules(List<RoutingRule> rules) { this.rules = rules != null ? rules : new ArrayList<>(); }

        public boolean hasRules() { return !rules.isEmpty(); }
    }

    /**
     * A single routing rule that maps files to a destination directory.
     *
     * <p>A rule can match in two ways (checked in order, first match wins):
     * <ol>
     *   <li><b>patterns</b> — glob patterns matched against the file's basename</li>
     *   <li><b>keywords</b> — strings matched (case-insensitive) against the
     *       companion {@code .synthesis.md} file content, enabling routing of
     *       UUID-named or generically-named images enriched via vision (#142)</li>
     * </ol>
     */
    public static class RoutingRule {
        private String name = "";
        private List<String> patterns = new ArrayList<>();
        private List<String> keywords = new ArrayList<>();
        private String destination = "";

        /** Human-readable name for this rule (shown in route output). */
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }

        /** Glob patterns matched against the file's basename (e.g., "Synthesis_*.pdf"). */
        public List<String> getPatterns() { return patterns; }
        public void setPatterns(List<String> patterns) { this.patterns = patterns != null ? patterns : new ArrayList<>(); }

        /**
         * Keywords matched (case-insensitive) against the companion .synthesis.md content.
         * Any single keyword hit is sufficient to route the file (OR logic).
         * Checked only when no pattern matched. E.g., ["Synthesis", "knowledge graph"].
         */
        public List<String> getKeywords() { return keywords; }
        public void setKeywords(List<String> keywords) { this.keywords = keywords != null ? keywords : new ArrayList<>(); }

        /** Returns true if this rule has at least one keyword to match against. */
        public boolean hasKeywords() { return !keywords.isEmpty(); }

        /** Absolute path to the destination directory. */
        public String getDestination() { return destination; }
        public void setDestination(String destination) { this.destination = destination; }
    }

    /**
     * Report generation settings (v1.10.0+).
     */
    public static class ReportConfig {
        /**
         * Directory where workspace-level reports are saved.
         * Relative paths are resolved against the workspace root.
         * Absolute paths are used as-is.
         * Default: null (uses .synthesis/reports/).
         */
        private String outputDir;

        public String getOutputDir() { return outputDir; }
        public void setOutputDir(String outputDir) { this.outputDir = outputDir; }
    }

    /**
     * Notion workspace source configuration (v1.29.0+).
     *
     * <p>When enabled, Synthesis treats a Notion workspace as a first-class source,
     * syncing pages into the index as virtual Markdown files alongside local files.
     *
     * <p>Example YAML:
     * <pre>
     * notion:
     *   enabled: true
     *   token: "ntn_..."
     *   rootPageId: "abc123"
     *   pollIntervalMinutes: 15
     *   maxPagesPerSync: 500
     *   cacheContent: true
     * </pre>
     */
    public static class NotionConfig {
        private boolean enabled = false;
        private String token;
        private String rootPageId;
        private int pollIntervalMinutes = 15;
        private int maxPagesPerSync = 500;
        private boolean cacheContent = true;

        /** Whether Notion integration is enabled. */
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        /** Notion integration token (starts with {@code ntn_} or {@code secret_}). */
        public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }

        /** Root page ID to use as the sync starting point. */
        public String getRootPageId() { return rootPageId; }
        public void setRootPageId(String rootPageId) { this.rootPageId = rootPageId; }

        /** Interval in minutes between automatic sync polls. */
        public int getPollIntervalMinutes() { return pollIntervalMinutes; }
        public void setPollIntervalMinutes(int pollIntervalMinutes) { this.pollIntervalMinutes = pollIntervalMinutes; }

        /** Maximum number of pages to sync in a single poll cycle. */
        public int getMaxPagesPerSync() { return maxPagesPerSync; }
        public void setMaxPagesPerSync(int maxPagesPerSync) { this.maxPagesPerSync = maxPagesPerSync; }

        /** Whether to cache page Markdown content locally for offline access. */
        public boolean isCacheContent() { return cacheContent; }
        public void setCacheContent(boolean cacheContent) { this.cacheContent = cacheContent; }
    }

    /**
     * Confluence Cloud workspace source configuration.
     *
     * <p>v1 uses API-token (Basic) auth only — OAuth 2.0 (3LO) is a deferred
     * fast-follow (see RFC #541). {@code email} + {@code apiToken} form the
     * Basic auth credential pair, the same scheme Confluence Cloud and Jira
     * Cloud share.
     */
    public static class ConfluenceConfig {
        private boolean enabled = false;
        private String baseUrl;
        private String email;
        private String apiToken;
        private List<String> spaceKeys = new ArrayList<>();
        private int pollIntervalMinutes = 15;
        private int maxPagesPerSync = 500;
        private boolean cacheContent = true;

        /** Whether Confluence integration is enabled. */
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        /** Confluence Cloud site base URL (e.g. {@code https://yoursite.atlassian.net/wiki}). */
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

        /** Atlassian account email used as the Basic auth username. */
        public String getEmail() { return email; }
        public void setEmail(String email) { this.email = email; }

        /** Confluence/Atlassian API token used as the Basic auth password. */
        public String getApiToken() { return apiToken; }
        public void setApiToken(String apiToken) { this.apiToken = apiToken; }

        /** Space keys to sync (e.g. {@code ["ENG", "PROD"]}). */
        public List<String> getSpaceKeys() { return spaceKeys; }
        public void setSpaceKeys(List<String> spaceKeys) {
            this.spaceKeys = spaceKeys != null ? spaceKeys : new ArrayList<>();
        }

        /** Interval in minutes between automatic sync polls. */
        public int getPollIntervalMinutes() { return pollIntervalMinutes; }
        public void setPollIntervalMinutes(int pollIntervalMinutes) { this.pollIntervalMinutes = pollIntervalMinutes; }

        /** Maximum number of pages to sync in a single poll cycle. */
        public int getMaxPagesPerSync() { return maxPagesPerSync; }
        public void setMaxPagesPerSync(int maxPagesPerSync) { this.maxPagesPerSync = maxPagesPerSync; }

        /** Whether to cache page Markdown content locally for offline access. */
        public boolean isCacheContent() { return cacheContent; }
        public void setCacheContent(boolean cacheContent) { this.cacheContent = cacheContent; }
    }

    /**
     * Configuration for the Jira Cloud workspace source (RFC #542).
     *
     * <p>Unlike Notion, Jira Cloud is tenant-specific (no fixed API host), so a
     * {@code baseUrl} is required. Auth uses an Atlassian account email + API
     * token over HTTP Basic auth (not OAuth) — see
     * {@code https://id.atlassian.com/manage-profile/security/api-tokens}.
     *
     * <p>Scoping is via either {@code projectKeys} (a convenience list, turned
     * into a JQL {@code project in (...)} clause) or an explicit {@code jqlFilter}
     * that takes full precedence when set.
     *
     * <p>Example YAML:
     * <pre>
     * jira:
     *   enabled: true
     *   baseUrl: "https://yourcompany.atlassian.net"
     *   email: "you@yourcompany.com"
     *   apiToken: "..."
     *   projectKeys: ["PROJ"]
     *   pollIntervalMinutes: 15
     *   maxIssuesPerSync: 500
     * </pre>
     */
    public static class JiraConfig {
        private boolean enabled = false;
        private String baseUrl;
        private String email;
        private String apiToken;
        private List<String> projectKeys = new ArrayList<>();
        private String jqlFilter;
        private int pollIntervalMinutes = 15;
        private int maxIssuesPerSync = 500;
        private boolean cacheContent = true;

        /** Whether Jira integration is enabled. */
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        /** Jira Cloud site base URL, e.g. {@code https://yourcompany.atlassian.net}. */
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

        /** Atlassian account email used for Basic auth. */
        public String getEmail() { return email; }
        public void setEmail(String email) { this.email = email; }

        /** Jira API token (the Basic auth password). */
        public String getApiToken() { return apiToken; }
        public void setApiToken(String apiToken) { this.apiToken = apiToken; }

        /** Convenience list of project keys to scope the sync to (builds a JQL clause). */
        public List<String> getProjectKeys() { return projectKeys; }
        public void setProjectKeys(List<String> projectKeys) {
            this.projectKeys = projectKeys != null ? projectKeys : new ArrayList<>();
        }

        /** Explicit JQL filter; takes precedence over {@code projectKeys} when set. */
        public String getJqlFilter() { return jqlFilter; }
        public void setJqlFilter(String jqlFilter) { this.jqlFilter = jqlFilter; }

        /** Interval in minutes between automatic sync polls. */
        public int getPollIntervalMinutes() { return pollIntervalMinutes; }
        public void setPollIntervalMinutes(int pollIntervalMinutes) { this.pollIntervalMinutes = pollIntervalMinutes; }

        /** Maximum number of issues to sync in a single poll cycle. */
        public int getMaxIssuesPerSync() { return maxIssuesPerSync; }
        public void setMaxIssuesPerSync(int maxIssuesPerSync) { this.maxIssuesPerSync = maxIssuesPerSync; }

        /** Whether to cache issue Markdown content locally for offline access. */
        public boolean isCacheContent() { return cacheContent; }
        public void setCacheContent(boolean cacheContent) { this.cacheContent = cacheContent; }
    }
}
