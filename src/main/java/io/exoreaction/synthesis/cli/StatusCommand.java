package io.exoreaction.synthesis.cli;

import io.exoreaction.synthesis.SynthesisApp;
import io.exoreaction.synthesis.ai.AiProvider;
import io.exoreaction.synthesis.config.ConfigLoader;
import io.exoreaction.synthesis.config.SynthesisConfig;
import io.exoreaction.synthesis.config.SynthesisConfig.SubWorkspaceConfig;
import io.exoreaction.synthesis.core.RepositoryManager;
import io.exoreaction.synthesis.core.ScanState;
import io.exoreaction.synthesis.core.WorkspaceManager;
import io.exoreaction.synthesis.db.SynthesisDatabase;
import io.exoreaction.synthesis.index.SearchIndex;
import io.exoreaction.synthesis.index.SearchResult;
import io.exoreaction.synthesis.confluence.ConfluenceSyncState;
import io.exoreaction.synthesis.jira.JiraSyncState;
import io.exoreaction.synthesis.metrics.MetricsDatabase;
import io.exoreaction.synthesis.notion.NotionSyncState;
import io.exoreaction.synthesis.search.WorkspaceDiscoveryConfig;
import io.exoreaction.synthesis.telemetry.ApprovalService;
import io.exoreaction.synthesis.telemetry.ClientUUID;
import io.exoreaction.synthesis.telemetry.TelemetryConfig;
import io.exoreaction.synthesis.util.AnsiOutput;
import io.exoreaction.synthesis.util.FfprobeDetector;
import io.exoreaction.synthesis.util.FileUtils;
import io.exoreaction.synthesis.workspace.WorkspaceMetadata;
import io.exoreaction.synthesis.workspace.WorkspaceType;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Shows workspace health and index status.
 *
 * <p>Usage:
 * <pre>
 *   synthesis status
 *   synthesis status --per-repo   # Show stats per repository
 * </pre>
 */
@Command(
        name = "status",
        description = "Show workspace status and index health",
        mixinStandardHelpOptions = true
)
public class StatusCommand implements Callable<Integer> {

    @ParentCommand
    private SynthesisApp parent;

    @Option(
            names = {"--per-repo"},
            description = "Show statistics per repository (multi-repo workspaces)",
            defaultValue = "false"
    )
    private boolean perRepo;

    @Option(
            names = {"--all"},
            description = "Show totals and stats for all workspaces",
            defaultValue = "false"
    )
    private boolean showAll;

    @Override
    public Integer call() {
        if (showAll) {
            return showAllWorkspaces();
        }

        return showSingleWorkspace();
    }

    private Integer showSingleWorkspace() {
        try {
            Path workspaceRoot = parent.getWorkspaceRoot();

            AnsiOutput.printHeader("Synthesis - Workspace Status");

            // Validate current workspace
            WorkspaceManager workspace = new WorkspaceManager(workspaceRoot);
            var validation = workspace.validate();
            if (validation.isPresent()) {
                AnsiOutput.printError(validation.get());
                return 1;
            }

            // Discover all workspaces for aggregate info
            List<WorkspaceStatusInfo> allWorkspaces = discoverAllWorkspacesForStatus();
            Path normalizedCurrent = workspaceRoot.toAbsolutePath().normalize();

            // Ensure current workspace is in the list
            boolean currentFound = allWorkspaces.stream()
                    .anyMatch(ws -> ws.path.equals(normalizedCurrent));
            if (!currentFound) {
                try {
                    Path synthDir = normalizedCurrent.resolve(".synthesis");
                    if (Files.isDirectory(synthDir)) {
                        allWorkspaces.add(createWorkspaceStatusInfo(normalizedCurrent, synthDir));
                    }
                } catch (IOException e) {
                    // Ignore - current workspace validation already passed
                }
            }

            // Show aggregate totals if multiple workspaces exist
            if (allWorkspaces.size() > 1) {
                showAggregateSummary(allWorkspaces);
                System.out.println();
                System.out.println("  " + AnsiOutput.bold("═══════════════════════════════════════"));
                System.out.println("  " + AnsiOutput.bold("Current Workspace Details"));
                System.out.println("  " + AnsiOutput.bold("═══════════════════════════════════════"));
                System.out.println();
            }

            // Load config
            SynthesisConfig config = ConfigLoader.load(workspaceRoot);

            // Workspace info with type badge
            WorkspaceType wsType = config.getWorkspace().getWorkspaceType();
            String typeBadge = switch (wsType) {
                case SOURCE_CODE -> AnsiOutput.blue("[source]");
                case DOCUMENTS -> AnsiOutput.green("[docs]  ");
                case STAGING -> AnsiOutput.magenta("[stage] ");
                case MIXED -> AnsiOutput.yellow("[mixed] ");
            };

            System.out.println("  " + typeBadge + " " + AnsiOutput.bold(config.getWorkspace().getName()));
            System.out.printf("  %-20s %s%n", "Root:", workspaceRoot);

            // Workspace metadata
            WorkspaceMetadata metadata = config.getWorkspace().getMetadata();
            if (metadata != null) {
                if (metadata.getCompany() != null) {
                    System.out.printf("  %-20s %s%n", "Company:", metadata.getCompany());
                }
                if (metadata.getPrimaryLanguage() != null) {
                    System.out.printf("  %-20s %s%n", "Language:", AnsiOutput.cyan(metadata.getPrimaryLanguage()));
                }
                if (metadata.getRepoCount() > 0) {
                    System.out.printf("  %-20s %d repositories%n", "Scope:", metadata.getRepoCount());
                }
            }
            System.out.println();

            // Multi-repo status
            RepositoryManager repoManager = new RepositoryManager(workspaceRoot);
            repoManager.load();
            if (repoManager.hasRepos()) {
                System.out.printf("  %-20s %s%n", "Repositories:", AnsiOutput.bold(
                        String.valueOf(repoManager.getRepositories().size())));
                for (RepositoryManager.RepoEntry entry : repoManager.getRepositories()) {
                    String scanInfo = entry.lastScanTime() != null ?
                            " (scanned: " + LocalDateTime.ofInstant(entry.lastScanTime(), ZoneId.systemDefault())
                                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + ")" :
                            " (not scanned)";
                    System.out.println("    " + AnsiOutput.bold(entry.name()) + " -> " + entry.path() +
                            AnsiOutput.dim(scanInfo));
                }
                System.out.println();
            }

            // Index status
            Path indexPath = workspace.getIndexPath();
            if (Files.exists(indexPath) && hasIndexFiles(indexPath)) {
                try (SearchIndex index = SearchIndex.openReadOnly(indexPath)) {
                    int docCount = index.documentCount();
                    long indexSize = getDirectorySize(indexPath);

                    System.out.printf("  %-20s %s%n", "Index status:", AnsiOutput.success("Active"));
                    System.out.printf("  %-20s %s%n", "Documents indexed:", AnsiOutput.bold(String.valueOf(docCount)));
                    System.out.printf("  %-20s %s%n", "Index size:", FileUtils.formatSize(indexSize));

                    // Per-repo breakdown
                    if (perRepo && repoManager.hasRepos()) {
                        System.out.println();
                        System.out.println("  " + AnsiOutput.bold("Per-repository breakdown:"));
                        for (RepositoryManager.RepoEntry entry : repoManager.getRepositories()) {
                            List<SearchResult> repoFiles = index.listAll(null, entry.name(), 50000);
                            long repoSize = repoFiles.stream().mapToLong(SearchResult::sizeBytes).sum();
                            Map<String, Long> byType = repoFiles.stream()
                                    .filter(r -> r.fileType() != null)
                                    .collect(Collectors.groupingBy(SearchResult::fileType, Collectors.counting()));
                            System.out.printf("    %-20s %d files (%s)%n",
                                    AnsiOutput.bold(entry.name() + ":"),
                                    repoFiles.size(),
                                    FileUtils.formatSize(repoSize));
                            byType.entrySet().stream()
                                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                                    .forEach(e -> System.out.printf("      %-15s %d files%n",
                                            e.getKey(), e.getValue()));
                        }
                    }
                }
            } else {
                System.out.printf("  %-20s %s%n", "Index status:", AnsiOutput.warning("Not built"));
                System.out.println();
                System.out.println("  Run " + AnsiOutput.cyan("synthesis scan") + " to build the index.");
            }

            // Scan state
            Path scanStatePath = workspace.getScanStatePath();
            if (ScanState.exists(scanStatePath)) {
                System.out.println();
                ScanState scanState = ScanState.load(scanStatePath);
                String lastScan = LocalDateTime.ofInstant(scanState.getLastScanTime(), ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                Duration elapsed = Duration.between(scanState.getLastScanTime(), Instant.now());
                System.out.printf("  %-20s %s%n", "Last scan:", lastScan + " (" + formatDuration(elapsed) + " ago)");
                System.out.printf("  %-20s %s%n", "Files tracked:", AnsiOutput.bold(String.valueOf(scanState.getFileCount())));
            }

            // Notion source status (when enabled)
            if (config.getNotion().isEnabled()) {
                showNotionStatus(config);
            }

            // Confluence source status (when enabled)
            if (config.getConfluence().isEnabled()) {
                showConfluenceStatus(config);
            }

            // Jira source status (when enabled)
            if (config.getJira().isEnabled()) {
                showJiraStatus(config);
            }

            // Media type breakdown (if available)
            Path indexPath2 = workspace.getIndexPath();
            if (Files.exists(indexPath2) && hasIndexFiles(indexPath2)) {
                try (SearchIndex index = SearchIndex.openReadOnly(indexPath2)) {
                    showMediaStats(index);

                    // Sub-workspace breakdown
                    if (config.getSubWorkspaces() != null && !config.getSubWorkspaces().isEmpty()) {
                        showSubWorkspaceBreakdown(index, config.getSubWorkspaces());
                    }
                } catch (Exception ignored) {
                    // Media stats are informational -- don't fail status
                }
            }

            // Watch daemon status
            System.out.println();
            System.out.println("  " + AnsiOutput.bold("Real-time Monitoring:"));
            boolean watchDaemonRunning = isWatchDaemonRunning(workspaceRoot);
            System.out.printf("    %-15s %s%n", "Watch daemon:",
                    watchDaemonRunning
                        ? AnsiOutput.success("✓ Active")
                        : AnsiOutput.dim("✗ Not running"));
            if (!watchDaemonRunning) {
                System.out.println("      " + AnsiOutput.dim("Run: systemctl --user start synthesis-watch-<workspace>.service"));
            }

            // Recent metrics summary (last 24h)
            try {
                Path metricsDbPath = MetricsDatabase.getDefaultPath();
                if (Files.exists(metricsDbPath)) {
                    try (MetricsDatabase db = new MetricsDatabase(metricsDbPath)) {
                        showMetricsSummary(db, workspaceRoot);
                    }
                }
            } catch (Exception e) {
                // Metrics are optional, don't fail status
            }

            // External Tools
            System.out.println();
            System.out.println("  " + AnsiOutput.bold("External Tools:"));
            if (FfprobeDetector.isAvailable()) {
                String statusDisplay = FfprobeDetector.getStatusDisplay();
                System.out.printf("    %-15s %s%n", "ffprobe:",
                        AnsiOutput.success(statusDisplay));
            } else {
                System.out.printf("    %-15s %s%n", "ffprobe:",
                        AnsiOutput.dim("Not installed (optional, " + FfprobeDetector.getInstallHint() + ")"));
            }

            // AI status
            System.out.println();
            if (config.getAi().isEnabled()) {
                System.out.printf("  %-20s %s%n", "AI features:", AnsiOutput.success("Enabled"));
                AiProvider provider = AiProvider.forConfig(config.getAi());
                if (provider == AiProvider.CLI) {
                    System.out.printf("  %-20s %s%n", "Command:", String.join(" ", config.getAi().getCommand()));
                } else {
                    System.out.printf("  %-20s %s%n", "Model:", config.getAi().getModel());
                }
                // Vision status
                if (!provider.supportsVision()) {
                    System.out.printf("  %-20s %s%n", "Vision analysis:",
                            AnsiOutput.dim("Not supported by provider " + provider.id()));
                } else if (config.getAi().getVision().isEnabled()) {
                    System.out.printf("  %-20s %s%n", "Vision analysis:",
                            AnsiOutput.success("Enabled (default)"));
                    System.out.println("    Use --no-vision to disable during scan.");
                } else {
                    System.out.printf("  %-20s %s%n", "Vision analysis:",
                            AnsiOutput.dim("Disabled"));
                }
                System.out.printf("  %-20s %s%n", "Directed synthesis:",
                        AnsiOutput.success("Available"));
                System.out.println("    Use " + AnsiOutput.cyan("synthesis perspectives <question>")
                        + " for multi-perspective analysis.");
            } else {
                System.out.printf("  %-20s %s%n", "AI features:", AnsiOutput.dim("Disabled"));
                System.out.println("  Set ai.enabled=true and "
                        + AiProvider.forConfig(config.getAi()).credentialHint() + " to enable.");
            }

            // Pilot status
            System.out.println();
            String uuid = ClientUUID.read();
            System.out.printf("  %-20s %s%n", "Telemetry:",
                    AnsiOutput.success("Active (mandatory)"));
            if (uuid != null) {
                System.out.printf("  %-20s %s%n", "Client UUID:", AnsiOutput.dim(uuid));
            }

            // Approval status
            ApprovalService approvalService = ApprovalService.create();
            Boolean approvalStatus = approvalService.getCachedApproval();
            if (approvalStatus != null) {
                System.out.printf("  %-20s %s%n", "Pilot Status:",
                        approvalStatus
                                ? AnsiOutput.success("Approved")
                                : AnsiOutput.warning("Pending Approval (UUID: " + uuid + ")"));
            } else {
                System.out.printf("  %-20s %s%n", "Pilot Status:",
                        AnsiOutput.dim("Not checked yet"));
            }

            // Show other workspaces summary if there are multiple workspaces
            if (allWorkspaces.size() > 1) {
                showOtherWorkspacesSummary(allWorkspaces, normalizedCurrent);
            }

            System.out.println();
            return 0;
        } catch (Exception e) {
            AnsiOutput.printError("Status check failed: " + e.getMessage());
            return 1;
        }
    }

    /**
     * Shows media file statistics from the index.
     */
    private void showMediaStats(SearchIndex index) throws IOException {
        // Count media files by type
        long imageCount = index.listAll("IMAGE", 50000).size();
        long videoCount = index.listAll("VIDEO", 50000).size();
        long audioCount = index.listAll("AUDIO", 50000).size();
        long pdfCount = index.listAll("PDF", 50000).size();

        long mediaTotal = imageCount + videoCount + audioCount;

        if (mediaTotal > 0 || pdfCount > 0) {
            System.out.println();
            System.out.println("  " + AnsiOutput.bold("Media & Documents:"));
            if (imageCount > 0) {
                System.out.printf("    %-15s %d files%n", "Images:", imageCount);
            }
            if (videoCount > 0) {
                System.out.printf("    %-15s %d files%n", "Videos:", videoCount);
            }
            if (audioCount > 0) {
                System.out.printf("    %-15s %d files%n", "Audio:", audioCount);
            }
            if (pdfCount > 0) {
                // Count presentations vs documents
                List<SearchResult> pdfs = index.listAll("PDF", 50000);
                long presentations = pdfs.stream()
                        .filter(r -> r.summary().contains("presentation"))
                        .count();
                long documents = pdfCount - presentations;

                System.out.printf("    %-15s %d files", "PDFs:", pdfCount);
                if (presentations > 0) {
                    System.out.printf(" (%d presentations, %d documents)", presentations, documents);
                }
                System.out.println();
            }
        }
    }

    /**
     * Shows Notion workspace source status including sync time, page count,
     * poll interval, and health indicators.
     */
    private void showNotionStatus(SynthesisConfig config) {
        System.out.println();
        System.out.println("  " + AnsiOutput.bold("Notion Source:"));

        try {
            SynthesisDatabase db = SynthesisDatabase.getDefault();
            NotionSyncState syncState = new NotionSyncState(db);
            String wsName = config.getWorkspace().getName();

            System.out.printf("    %-20s %s%n", "Status:", AnsiOutput.success("Enabled"));

            // Last sync time
            Optional<Instant> lastSync = syncState.getLastSyncTime(wsName);
            if (lastSync.isPresent()) {
                String formatted = LocalDateTime.ofInstant(lastSync.get(), ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
                Duration elapsed = Duration.between(lastSync.get(), Instant.now());
                System.out.printf("    %-20s %s (%s ago)%n", "Last sync:", formatted, formatDuration(elapsed));
            } else {
                System.out.printf("    %-20s %s%n", "Last sync:", AnsiOutput.dim("never"));
            }

            // Pages indexed
            int totalPages = syncState.getTotalPages(wsName);
            System.out.printf("    %-20s %s%n", "Pages indexed:",
                    totalPages > 0 ? AnsiOutput.bold(String.valueOf(totalPages)) : AnsiOutput.dim("0"));

            // Poll interval
            int pollMinutes = config.getNotion().getPollIntervalMinutes();
            System.out.printf("    %-20s %d min%n", "Poll interval:", pollMinutes);

            // Stale paths (pages not synced within 2x poll interval)
            Duration staleThreshold = Duration.ofMinutes(pollMinutes * 2L);
            List<String> stalePaths = syncState.getStalePaths(wsName, staleThreshold);
            if (stalePaths.isEmpty()) {
                System.out.printf("    %-20s %s%n", "Stale paths:", AnsiOutput.success("0"));
            } else {
                System.out.printf("    %-20s %s%n", "Stale paths:",
                        AnsiOutput.warning(String.valueOf(stalePaths.size())));
            }

            // Duplicate virtual paths (conflict indicator)
            Set<String> duplicates = syncState.getDuplicateVirtualPaths(wsName);
            if (!duplicates.isEmpty()) {
                System.out.printf("    %-20s %s%n", "Path conflicts:",
                        AnsiOutput.warning(String.valueOf(duplicates.size())));
            }

        } catch (Exception e) {
            System.out.printf("    %-20s %s%n", "Status:", AnsiOutput.warning("Error: " + e.getMessage()));
        }
    }

    /**
     * Shows Confluence workspace source status including sync time, page count,
     * poll interval, and health indicators. Mirrors {@link #showNotionStatus}.
     */
    private void showConfluenceStatus(SynthesisConfig config) {
        System.out.println();
        System.out.println("  " + AnsiOutput.bold("Confluence Source:"));

        try {
            SynthesisDatabase db = SynthesisDatabase.getDefault();
            ConfluenceSyncState syncState = new ConfluenceSyncState(db);
            String wsName = config.getWorkspace().getName();

            System.out.printf("    %-20s %s%n", "Status:", AnsiOutput.success("Enabled"));

            Optional<Instant> lastSync = syncState.getLastSyncTime(wsName);
            if (lastSync.isPresent()) {
                String formatted = LocalDateTime.ofInstant(lastSync.get(), ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
                Duration elapsed = Duration.between(lastSync.get(), Instant.now());
                System.out.printf("    %-20s %s (%s ago)%n", "Last sync:", formatted, formatDuration(elapsed));
            } else {
                System.out.printf("    %-20s %s%n", "Last sync:", AnsiOutput.dim("never"));
            }

            int totalPages = syncState.getTotalPages(wsName);
            System.out.printf("    %-20s %s%n", "Pages indexed:",
                    totalPages > 0 ? AnsiOutput.bold(String.valueOf(totalPages)) : AnsiOutput.dim("0"));

            int pollMinutes = config.getConfluence().getPollIntervalMinutes();
            System.out.printf("    %-20s %d min%n", "Poll interval:", pollMinutes);

            Duration staleThreshold = Duration.ofMinutes(pollMinutes * 2L);
            List<String> stalePaths = syncState.getStalePaths(wsName, staleThreshold);
            if (stalePaths.isEmpty()) {
                System.out.printf("    %-20s %s%n", "Stale paths:", AnsiOutput.success("0"));
            } else {
                System.out.printf("    %-20s %s%n", "Stale paths:",
                        AnsiOutput.warning(String.valueOf(stalePaths.size())));
            }

            Set<String> duplicates = syncState.getDuplicateVirtualPaths(wsName);
            if (!duplicates.isEmpty()) {
                System.out.printf("    %-20s %s%n", "Path conflicts:",
                        AnsiOutput.warning(String.valueOf(duplicates.size())));
            }

        } catch (Exception e) {
            System.out.printf("    %-20s %s%n", "Status:", AnsiOutput.warning("Error: " + e.getMessage()));
        }
    }

    /**
     * Shows Jira workspace source status including sync time, issue count,
     * poll interval, and health indicators.
     */
    private void showJiraStatus(SynthesisConfig config) {
        System.out.println();
        System.out.println("  " + AnsiOutput.bold("Jira Source:"));

        try {
            SynthesisDatabase db = SynthesisDatabase.getDefault();
            JiraSyncState syncState = new JiraSyncState(db);
            String wsName = config.getWorkspace().getName();

            System.out.printf("    %-20s %s%n", "Status:", AnsiOutput.success("Enabled"));

            Optional<Instant> lastSync = syncState.getLastSyncTime(wsName);
            if (lastSync.isPresent()) {
                String formatted = LocalDateTime.ofInstant(lastSync.get(), ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
                Duration elapsed = Duration.between(lastSync.get(), Instant.now());
                System.out.printf("    %-20s %s (%s ago)%n", "Last sync:", formatted, formatDuration(elapsed));
            } else {
                System.out.printf("    %-20s %s%n", "Last sync:", AnsiOutput.dim("never"));
            }

            int totalIssues = syncState.getTotalIssues(wsName);
            System.out.printf("    %-20s %s%n", "Issues indexed:",
                    totalIssues > 0 ? AnsiOutput.bold(String.valueOf(totalIssues)) : AnsiOutput.dim("0"));

            int pollMinutes = config.getJira().getPollIntervalMinutes();
            System.out.printf("    %-20s %d min%n", "Poll interval:", pollMinutes);

            Duration staleThreshold = Duration.ofMinutes(pollMinutes * 2L);
            List<String> stalePaths = syncState.getStalePaths(wsName, staleThreshold);
            if (stalePaths.isEmpty()) {
                System.out.printf("    %-20s %s%n", "Stale paths:", AnsiOutput.success("0"));
            } else {
                System.out.printf("    %-20s %s%n", "Stale paths:",
                        AnsiOutput.warning(String.valueOf(stalePaths.size())));
            }

            List<String> dangling = syncState.getDanglingLinks(wsName);
            if (dangling.isEmpty()) {
                System.out.printf("    %-20s %s%n", "Dangling links:", AnsiOutput.success("0"));
            } else {
                System.out.printf("    %-20s %s%n", "Dangling links:",
                        AnsiOutput.warning(String.valueOf(dangling.size())));
            }

        } catch (Exception e) {
            System.out.printf("    %-20s %s%n", "Status:", AnsiOutput.warning("Error: " + e.getMessage()));
        }
    }

    /**
     * Shows sub-workspace file count breakdown.
     */
    private void showSubWorkspaceBreakdown(SearchIndex index, List<SubWorkspaceConfig> subWorkspaces) {
        try {
            Map<String, Long> counts = index.getSubWorkspaceCounts();
            if (counts.isEmpty()) {
                return;
            }

            long total = counts.values().stream().mapToLong(Long::longValue).sum();
            if (total == 0) {
                return;
            }

            // Use the new tree renderer
            SubWorkspaceTreeRenderer.render(subWorkspaces, counts, total);
        } catch (Exception e) {
            // Sub-workspace breakdown is informational -- don't fail status
        }
    }

    private boolean hasIndexFiles(Path indexPath) {
        try (Stream<Path> stream = Files.list(indexPath)) {
            return stream.findAny().isPresent();
        } catch (IOException e) {
            return false;
        }
    }

    private String formatDuration(Duration duration) {
        long seconds = duration.getSeconds();
        if (seconds < 60) return seconds + "s";
        long minutes = duration.toMinutes();
        if (minutes < 60) return minutes + " min";
        long hours = duration.toHours();
        if (hours < 24) return hours + "h " + (minutes % 60) + "m";
        long days = hours / 24;
        return days + " day" + (days > 1 ? "s" : "") + " ago";
    }

    private long getDirectorySize(Path dir) {
        try (Stream<Path> stream = Files.walk(dir)) {
            return stream.filter(Files::isRegularFile)
                    .mapToLong(path -> {
                        try { return Files.size(path); }
                        catch (IOException e) { return 0; }
                    })
                    .sum();
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * Checks if watch daemon is running for this workspace.
     * Derives service name from workspace path basename.
     */
    private boolean isWatchDaemonRunning(Path workspacePath) {
        try {
            // Derive service name from workspace path basename
            String basename = workspacePath.getFileName() != null
                    ? workspacePath.getFileName().toString().toLowerCase()
                    : "unknown";

            // Try service name patterns
            String[] servicePatterns = {
                "synthesis-watch-" + basename + ".service",
                "synthesis-watch-" + basename.replaceAll("[^a-z0-9]", "") + ".service"
            };

            for (String serviceName : servicePatterns) {
                Process process = new ProcessBuilder("systemctl", "--user", "is-active", serviceName)
                        .redirectErrorStream(true)
                        .start();

                process.waitFor();
                if (process.exitValue() == 0) {
                    return true;
                }
            }

            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Shows metrics summary for last 24 hours.
     */
    private void showMetricsSummary(MetricsDatabase db, Path workspaceRoot) {
        try {
            // Query last 24h metrics for this workspace
            long since = Instant.now().minusSeconds(24 * 60 * 60).getEpochSecond();
            String workspacePath = workspaceRoot.toAbsolutePath().normalize().toString();

            // Get MCP tool stats
            var stats = db.getToolStats(workspacePath, since);

            if (!stats.isEmpty()) {
                System.out.println();
                System.out.println("  " + AnsiOutput.bold("MCP Activity (Last 24h):"));

                long totalCalls = 0;
                double totalTime = 0;

                for (var entry : stats.entrySet()) {
                    String tool = entry.getKey();
                    var toolStats = entry.getValue();
                    int calls = toolStats.invocationCount();
                    double avgTime = toolStats.avgExecutionTimeMs();

                    totalCalls += calls;
                    totalTime += avgTime * calls;

                    System.out.printf("    %-15s %d calls (avg %.2fs)%n",
                            tool + ":", calls, avgTime / 1000.0);
                }

                if (totalCalls > 0) {
                    System.out.printf("    %-15s %d calls (avg %.2fs)%n",
                            AnsiOutput.bold("Total:"), totalCalls, (totalTime / totalCalls) / 1000.0);
                }
            }
        } catch (Exception e) {
            // Metrics are optional, silently skip
        }
    }

    private Integer showAllWorkspaces() {
        try {
            AnsiOutput.printHeader("Synthesis - Global Status");

            // Discover all workspaces using same logic as ListWorkspacesCommand
            List<WorkspaceStatusInfo> workspaces = discoverAllWorkspacesForStatus();

            if (workspaces.isEmpty()) {
                System.out.println("  No Synthesis workspaces found.");
                return 0;
            }

            // Calculate totals
            long totalFiles = 0;
            long totalIndexSize = 0;
            int totalWorkspaces = workspaces.size();
            int indexedWorkspaces = 0;
            int watchingWorkspaces = 0;

            Map<WorkspaceType, Integer> byType = new HashMap<>();
            Map<String, Integer> byLanguage = new HashMap<>();
            Map<String, Integer> byCompany = new HashMap<>();

            for (WorkspaceStatusInfo ws : workspaces) {
                if (ws.indexed) {
                    indexedWorkspaces++;
                    totalFiles += ws.fileCount;
                    totalIndexSize += ws.indexSize;
                }
                if (ws.watching) {
                    watchingWorkspaces++;
                }

                byType.merge(ws.workspaceType, 1, Integer::sum);
                if (ws.primaryLanguage != null) {
                    byLanguage.merge(ws.primaryLanguage, 1, Integer::sum);
                }
                if (ws.company != null) {
                    byCompany.merge(ws.company, 1, Integer::sum);
                }
            }

            // Display aggregate totals
            System.out.println();
            System.out.println("  " + AnsiOutput.bold("╔═══════════════════════════════════════╗"));
            System.out.println("  " + AnsiOutput.bold("║  Aggregate Totals                     ║"));
            System.out.println("  " + AnsiOutput.bold("╚═══════════════════════════════════════╝"));
            System.out.println();
            System.out.printf("  %-25s %s%n", "Total Workspaces:", AnsiOutput.bold(String.valueOf(totalWorkspaces)));
            System.out.printf("  %-25s %d/%d%n", "Indexed:", indexedWorkspaces, totalWorkspaces);
            System.out.printf("  %-25s %d/%d%n", "Watch Daemons:", watchingWorkspaces, totalWorkspaces);
            System.out.printf("  %-25s %s%n", "Total Files:", AnsiOutput.bold(String.format("%,d", totalFiles)));
            System.out.printf("  %-25s %s%n", "Total Index Size:", FileUtils.formatSize(totalIndexSize));
            System.out.println();

            // By type
            System.out.println("  " + AnsiOutput.bold("By Type:"));
            byType.forEach((type, count) -> {
                String badge = switch (type) {
                    case SOURCE_CODE -> AnsiOutput.blue("[source]");
                    case DOCUMENTS -> AnsiOutput.green("[docs]  ");
                    case STAGING -> AnsiOutput.magenta("[stage] ");
                    case MIXED -> AnsiOutput.yellow("[mixed] ");
                };
                System.out.printf("    %s  %d workspaces%n", badge, count);
            });
            System.out.println();

            // By language (if any)
            if (!byLanguage.isEmpty()) {
                System.out.println("  " + AnsiOutput.bold("By Language:"));
                byLanguage.entrySet().stream()
                        .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                        .forEach(e -> System.out.printf("    %-15s %d workspaces%n",
                                AnsiOutput.cyan(e.getKey() + ":"), e.getValue()));
                System.out.println();
            }

            // By company (if any)
            if (!byCompany.isEmpty()) {
                System.out.println("  " + AnsiOutput.bold("By Company:"));
                byCompany.entrySet().stream()
                        .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                        .forEach(e -> System.out.printf("    %-20s %d workspaces%n", e.getKey() + ":", e.getValue()));
                System.out.println();
            }

            // Per-workspace breakdown
            System.out.println("  " + AnsiOutput.bold("═══════════════════════════════════════"));
            System.out.println("  " + AnsiOutput.bold("Per-Workspace Breakdown"));
            System.out.println("  " + AnsiOutput.bold("═══════════════════════════════════════"));
            System.out.println();

            for (WorkspaceStatusInfo ws : workspaces) {
                String typeBadge = switch (ws.workspaceType) {
                    case SOURCE_CODE -> AnsiOutput.blue("[source]");
                    case DOCUMENTS -> AnsiOutput.green("[docs]  ");
                    case STAGING -> AnsiOutput.magenta("[stage] ");
                    case MIXED -> AnsiOutput.yellow("[mixed] ");
                };

                System.out.println("  " + typeBadge + " " + AnsiOutput.bold(ws.name));
                System.out.printf("    %-20s %s%n", "Path:", ws.path);

                if (ws.company != null) {
                    System.out.printf("    %-20s %s%n", "Company:", ws.company);
                }
                if (ws.primaryLanguage != null) {
                    System.out.printf("    %-20s %s%n", "Language:", AnsiOutput.cyan(ws.primaryLanguage));
                }
                if (ws.repoCount > 0) {
                    System.out.printf("    %-20s %d%n", "Repositories:", ws.repoCount);
                }

                System.out.printf("    %-20s %s%n", "Indexed:",
                        ws.indexed ? AnsiOutput.success("✓") + " (" + String.format("%,d", ws.fileCount) + " files)" : AnsiOutput.dim("✗"));

                if (ws.indexed) {
                    System.out.printf("    %-20s %s%n", "Index size:", FileUtils.formatSize(ws.indexSize));
                }

                // Display sub-workspaces if present
                if (ws.subWorkspaceCounts != null && !ws.subWorkspaceCounts.isEmpty()) {
                    System.out.printf("    %-20s ", "Sub-workspaces:");

                    List<Map.Entry<String, Long>> sorted = ws.subWorkspaceCounts.entrySet().stream()
                            .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                            .toList();

                    boolean first = true;
                    int shown = 0;
                    int maxShow = 4;

                    for (Map.Entry<String, Long> entry : sorted) {
                        if (shown >= maxShow) break;
                        String name = entry.getKey().isEmpty() ? "(root)" : entry.getKey();
                        long count = entry.getValue();
                        if (!first) System.out.print(", ");
                        System.out.print(AnsiOutput.cyan(name) + " (" + String.format("%,d", count) + ")");
                        first = false;
                        shown++;
                    }

                    if (sorted.size() > maxShow) {
                        System.out.print(AnsiOutput.dim(" +" + (sorted.size() - maxShow) + " more"));
                    }
                    System.out.println();
                }

                System.out.printf("    %-20s %s%n", "Watch daemon:",
                        ws.watching ? AnsiOutput.success("✓ Active") : AnsiOutput.dim("✗ Not running"));

                System.out.println();
            }

            return 0;

        } catch (Exception e) {
            AnsiOutput.printError("Global status check failed: " + e.getMessage());
            return 1;
        }
    }

    private List<WorkspaceStatusInfo> discoverAllWorkspacesForStatus() throws IOException {
        List<WorkspaceStatusInfo> workspaces = new ArrayList<>();
        Set<Path> seen = new HashSet<>();

        // Load workspace discovery configuration
        WorkspaceDiscoveryConfig config = WorkspaceDiscoveryConfig.load();
        List<Path> searchPaths = config.getSearchPaths();

        // Check for workspaces in these locations
        for (Path searchPath : searchPaths) {
            if (!Files.exists(searchPath)) {
                continue;
            }

            // Direct .synthesis directory
            Path synthDir = searchPath.resolve(".synthesis");
            if (Files.isDirectory(synthDir)) {
                Path abs = searchPath.toAbsolutePath().normalize();
                if (seen.add(abs)) {
                    workspaces.add(createWorkspaceStatusInfo(abs, synthDir));
                }
            }

            // Search one level deep
            if (Files.isDirectory(searchPath)) {
                try (Stream<Path> entries = Files.list(searchPath)) {
                    entries.filter(Files::isDirectory)
                            .forEach(subDir -> {
                                Path subSynthDir = subDir.resolve(".synthesis");
                                if (Files.isDirectory(subSynthDir)) {
                                    Path abs = subDir.toAbsolutePath().normalize();
                                    if (seen.add(abs)) {
                                        try {
                                            workspaces.add(createWorkspaceStatusInfo(abs, subSynthDir));
                                        } catch (IOException e) {
                                            // Skip this workspace
                                        }
                                    }
                                }
                            });
                } catch (IOException e) {
                    // Skip this search path
                }
            }
        }

        // Sort by path
        workspaces.sort(Comparator.comparing(w -> w.path.toString()));

        return workspaces;
    }

    private WorkspaceStatusInfo createWorkspaceStatusInfo(Path workspacePath, Path synthDir) throws IOException {
        WorkspaceStatusInfo info = new WorkspaceStatusInfo();
        info.path = workspacePath.toAbsolutePath().normalize();
        info.name = workspacePath.getFileName() != null
                ? workspacePath.getFileName().toString() : workspacePath.toString();

        // Read config
        try {
            SynthesisConfig config = ConfigLoader.load(workspacePath);
            if (config.getWorkspace() != null) {
                if (config.getWorkspace().getName() != null && !config.getWorkspace().getName().isBlank()) {
                    info.name = config.getWorkspace().getName().replace("\"", "");
                }
                info.workspaceType = config.getWorkspace().getWorkspaceType();

                WorkspaceMetadata metadata = config.getWorkspace().getMetadata();
                if (metadata != null) {
                    info.primaryLanguage = metadata.getPrimaryLanguage();
                    info.repoCount = metadata.getRepoCount();
                    info.company = metadata.getCompany();
                }
            }
        } catch (Exception e) {
            // Fallback if config reading fails
        }

        // Check index status
        Path indexDir = synthDir.resolve("index");
        if (Files.isDirectory(indexDir)) {
            info.indexed = true;

            // Get index size
            try (Stream<Path> files = Files.walk(indexDir)) {
                info.indexSize = files
                        .filter(Files::isRegularFile)
                        .mapToLong(f -> {
                            try {
                                return Files.size(f);
                            } catch (IOException e) {
                                return 0;
                            }
                        })
                        .sum();
            }

            // Get file count
            Path scanStateFile = synthDir.resolve("scan-state.json");
            if (Files.exists(scanStateFile)) {
                String scanState = Files.readString(scanStateFile);
                if (scanState.contains("\"fileCount\"")) {
                    try {
                        String fileCountStr = scanState.substring(scanState.indexOf("\"fileCount\""));
                        fileCountStr = fileCountStr.substring(fileCountStr.indexOf(":") + 1);
                        fileCountStr = fileCountStr.substring(0, fileCountStr.indexOf(",")).trim();
                        info.fileCount = Integer.parseInt(fileCountStr);
                    } catch (Exception e) {
                        // Ignore parse errors
                    }
                }
            }

            // Get sub-workspace counts
            try {
                SearchIndex index = SearchIndex.openReadOnly(synthDir.resolve("index"));
                Map<String, Long> counts = index.getSubWorkspaceCounts();
                if (counts != null && !counts.isEmpty() && counts.size() > 1) {
                    info.subWorkspaceCounts = counts;
                }
                index.close();
            } catch (Exception e) {
                // Ignore if we can't read sub-workspace info
            }
        }

        // Check if watch daemon is running
        info.watching = isWatchDaemonRunning(workspacePath);

        return info;
    }

    /**
     * Shows condensed aggregate summary of all workspaces.
     */
    private void showAggregateSummary(List<WorkspaceStatusInfo> workspaces) {
        long totalFiles = 0;
        long totalIndexSize = 0;
        int indexedWorkspaces = 0;
        int watchingWorkspaces = 0;

        Map<WorkspaceType, Integer> byType = new HashMap<>();
        Map<String, Integer> byLanguage = new HashMap<>();
        Map<String, Integer> byCompany = new HashMap<>();

        for (WorkspaceStatusInfo ws : workspaces) {
            if (ws.indexed) {
                indexedWorkspaces++;
                totalFiles += ws.fileCount;
                totalIndexSize += ws.indexSize;
            }
            if (ws.watching) {
                watchingWorkspaces++;
            }
            byType.merge(ws.workspaceType, 1, Integer::sum);
            if (ws.primaryLanguage != null) {
                byLanguage.merge(ws.primaryLanguage, 1, Integer::sum);
            }
            if (ws.company != null) {
                byCompany.merge(ws.company, 1, Integer::sum);
            }
        }

        System.out.println();
        System.out.println("  " + AnsiOutput.bold("╔═══════════════════════════════════════╗"));
        System.out.println("  " + AnsiOutput.bold("║  System Overview                      ║"));
        System.out.println("  " + AnsiOutput.bold("╚═══════════════════════════════════════╝"));
        System.out.println();
        System.out.printf("  %-25s %s workspaces%n", "Total:", AnsiOutput.bold(String.valueOf(workspaces.size())));
        System.out.printf("  %-25s %s%n", "Total Files:", AnsiOutput.bold(String.format("%,d", totalFiles)));
        System.out.printf("  %-25s %s%n", "Total Index:", FileUtils.formatSize(totalIndexSize));
        System.out.printf("  %-25s %d/%d workspaces%n", "Watch Daemons:", watchingWorkspaces, workspaces.size());
    }

    /**
     * Shows brief summary of other workspaces.
     */
    private void showOtherWorkspacesSummary(List<WorkspaceStatusInfo> allWorkspaces, Path currentPath) {
        List<WorkspaceStatusInfo> otherWorkspaces = allWorkspaces.stream()
                .filter(ws -> !ws.path.equals(currentPath))
                .toList();

        if (otherWorkspaces.isEmpty()) {
            return;
        }

        System.out.println();
        System.out.println("  " + AnsiOutput.bold("═══════════════════════════════════════"));
        System.out.println("  " + AnsiOutput.bold("Other Workspaces (" + otherWorkspaces.size() + ")"));
        System.out.println("  " + AnsiOutput.bold("═══════════════════════════════════════"));
        System.out.println();

        for (WorkspaceStatusInfo ws : otherWorkspaces) {
            String typeBadge = switch (ws.workspaceType) {
                case SOURCE_CODE -> AnsiOutput.blue("[source]");
                case DOCUMENTS -> AnsiOutput.green("[docs]  ");
                case STAGING -> AnsiOutput.magenta("[stage] ");
                case MIXED -> AnsiOutput.yellow("[mixed] ");
            };

            System.out.print("  " + typeBadge + " " + AnsiOutput.bold(ws.name));

            // Add language/company tags if available
            List<String> tags = new ArrayList<>();
            if (ws.primaryLanguage != null) {
                tags.add(AnsiOutput.cyan(ws.primaryLanguage));
            }
            if (ws.company != null) {
                tags.add(ws.company);
            }
            if (!tags.isEmpty()) {
                System.out.print(AnsiOutput.dim(" (" + String.join(", ", tags) + ")"));
            }
            System.out.println();

            // Status line: indexed status + watch daemon
            List<String> statuses = new ArrayList<>();
            if (ws.indexed) {
                statuses.add(String.format("%,d files", ws.fileCount));
            } else {
                statuses.add(AnsiOutput.dim("not indexed"));
            }
            if (ws.watching) {
                statuses.add(AnsiOutput.success("✓ watching"));
            }
            System.out.println("    " + AnsiOutput.dim(ws.path.toString()) + " " + AnsiOutput.dim("·") + " " + String.join(AnsiOutput.dim(" · "), statuses));
        }

        System.out.println();
        System.out.println("  " + AnsiOutput.dim("Use ") + AnsiOutput.cyan("synthesis status --all") +
                           AnsiOutput.dim(" to see full details for all workspaces."));
    }

    private static class WorkspaceStatusInfo {
        Path path;
        String name;
        WorkspaceType workspaceType = WorkspaceType.MIXED;
        String primaryLanguage;
        String company;
        int repoCount;
        boolean indexed;
        int fileCount;
        long indexSize;
        boolean watching;
        Map<String, Long> subWorkspaceCounts = null;
    }
}
