package io.exoreaction.synthesis.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.exoreaction.synthesis.mcp.SynthesisToolHandler.McpToolException;
import io.exoreaction.synthesis.util.Version;

import java.io.*;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.logging.*;

/**
 * Synthesis MCP (Model Context Protocol) Server.
 *
 * <p>Implements the MCP specification (v2024-11-05) over JSON-RPC 2.0 on stdio,
 * exposing Synthesis search, relate, graph, and stats capabilities to AI agents
 * such as Claude Code, Cursor, and Aider.
 *
 * <h2>Protocol Flow</h2>
 * <ol>
 *   <li>Client sends {@code initialize} request</li>
 *   <li>Server responds with capabilities (tools list)</li>
 *   <li>Client sends {@code initialized} notification</li>
 *   <li>Client invokes tools via {@code tools/call} requests</li>
 *   <li>Client sends {@code shutdown} or closes connection</li>
 * </ol>
 *
 * <h2>Usage</h2>
 * <pre>
 *   java -jar synthesis-mcp-server.jar [--workspace /path/to/workspace]
 * </pre>
 *
 * <h2>Claude Code Integration</h2>
 * <pre>
 * ~/.claude/config.json:
 * {
 *   "mcpServers": {
 *     "synthesis": {
 *       "command": "synthesis-mcp-server",
 *       "args": ["--workspace", "/home/user/project"]
 *     }
 *   }
 * }
 * </pre>
 *
 * @author Thor Henning Hetland / eXOReaction
 * @see <a href="https://modelcontextprotocol.org/">MCP Specification</a>
 */
public class SynthesisMCPServer {

    private static final String PROTOCOL_VERSION = "2024-11-05";
    private static final String SERVER_NAME = "synthesis";

    private final ObjectMapper mapper;
    private final SynthesisToolHandler toolHandler;
    private final BufferedReader stdin;
    private final OutputStream stdout;
    final Logger log;
    private final String serverDisplayName;

    private volatile boolean running = true;

    /**
     * Creates an MCP server for a single workspace.
     */
    public SynthesisMCPServer(Path workspace) {
        this(workspace, List.of(), null);
    }

    /**
     * Creates an MCP server for multiple workspaces.
     *
     * @param defaultWorkspace  the primary workspace (first in list, or fallback)
     * @param additionalWorkspaces additional workspaces to search across
     * @param displayName optional display name for the server
     */
    public SynthesisMCPServer(Path defaultWorkspace, List<Path> additionalWorkspaces, String displayName) {
        this.mapper = new ObjectMapper();
        List<Path> allWorkspaces = new ArrayList<>();
        allWorkspaces.add(defaultWorkspace);
        allWorkspaces.addAll(additionalWorkspaces);
        this.toolHandler = new SynthesisToolHandler(mapper, defaultWorkspace, allWorkspaces);
        this.stdin = new BufferedReader(new InputStreamReader(System.in));
        this.stdout = System.out;
        this.log = setupLogging();
        this.serverDisplayName = displayName != null ? displayName : SERVER_NAME;
    }

    /**
     * Main entry point. Parses command-line arguments and starts the server.
     *
     * <p>Supports two modes:
     * <ul>
     *   <li>Single workspace: {@code --workspace /path/to/workspace}</li>
     *   <li>Multi-workspace: {@code --workspaces /path1,/path2,/path3 --name source}</li>
     * </ul>
     */
    public static void main(String[] args) {
        Path workspace = Path.of(".").toAbsolutePath().normalize();
        List<Path> workspacesList = null;
        String logLevel = "WARNING";
        String displayName = null;
        int httpPort = 0;
        String httpHost = McpHttpServer.DEFAULT_HOST;
        boolean httpHostGiven = false;

        // Parse simple command-line flags
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--workspace", "-w" -> {
                    if (i + 1 < args.length) {
                        workspace = Path.of(args[++i]).toAbsolutePath().normalize();
                    }
                }
                case "--workspaces" -> {
                    if (i + 1 < args.length) {
                        String paths = args[++i];
                        workspacesList = Arrays.stream(paths.split(","))
                                .map(String::trim)
                                .filter(s -> !s.isEmpty())
                                .map(s -> Path.of(s).toAbsolutePath().normalize())
                                .toList();
                    }
                }
                case "--name" -> {
                    if (i + 1 < args.length) {
                        displayName = args[++i];
                    }
                }
                case "--log-level" -> {
                    if (i + 1 < args.length) {
                        logLevel = args[++i].toUpperCase();
                    }
                }
                case "--http-port" -> {
                    if (i + 1 < args.length) {
                        try {
                            httpPort = Integer.parseInt(args[++i]);
                        } catch (NumberFormatException e) {
                            System.err.println("Invalid --http-port value: " + args[i]);
                            System.exit(1);
                        }
                    }
                }
                case "--http-host" -> {
                    if (i + 1 < args.length) {
                        httpHost = args[++i];
                        httpHostGiven = true;
                    } else {
                        System.err.println("--http-host needs an address");
                        System.exit(1);
                    }
                }
                case "--version", "-v" -> {
                    System.err.println(Version.getFullVersion() + " (MCP Server)");
                    System.exit(0);
                }
                case "--help", "-h" -> {
                    printHelp();
                    System.exit(0);
                }
            }
        }

        // Configure root logger level
        Logger.getLogger("io.exoreaction.synthesis.mcp").setLevel(Level.parse(logLevel));

        SynthesisMCPServer server;
        if (workspacesList != null && !workspacesList.isEmpty()) {
            // Multi-workspace mode
            Path primary = workspacesList.get(0);
            List<Path> additional = workspacesList.size() > 1
                    ? workspacesList.subList(1, workspacesList.size())
                    : List.of();
            server = new SynthesisMCPServer(primary, additional, displayName);
            server.log.info("Starting Synthesis MCP Server v" + Version.getVersion() + " (multi-workspace)");
            for (Path ws : workspacesList) {
                server.log.info("  Workspace: " + ws);
            }
        } else {
            // Single workspace mode (backward compatible)
            server = new SynthesisMCPServer(workspace);
            server.log.info("Starting Synthesis MCP Server v" + Version.getVersion());
            server.log.info("Workspace: " + workspace);
        }
        server.log.info("Protocol: MCP " + PROTOCOL_VERSION);

        // Graceful shutdown
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.running = false;
            server.log.info("Shutting down MCP server");
        }));

        if (httpHostGiven && httpPort <= 0) {
            server.log.warning("--http-host is ignored without --http-port");
        }

        if (httpPort > 0) {
            // HTTP mode: start embedded server and block the main thread
            try {
                new McpHttpServer(httpHost, httpPort, server, server.log).start();
            } catch (java.io.IOException e) {
                server.log.severe("Failed to start HTTP server on " + httpHost + ":" + httpPort + ": " + e.getMessage());
                System.exit(1);
            }
            // Block until the process is killed; the HTTP server runs on virtual threads
            try {
                Thread.currentThread().join();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        } else {
            // Default stdio mode (unchanged)
            server.run();
        }
    }

    /**
     * Main protocol loop. Reads JSON-RPC requests from stdin,
     * dispatches them, and writes responses to stdout.
     */
    public void run() {
        try {
            while (running) {
                String line = stdin.readLine();
                if (line == null) {
                    log.info("Stdin closed, shutting down");
                    break;
                }

                line = line.trim();
                if (line.isEmpty()) continue;

                log.fine("Received: " + line);

                try {
                    JsonNode node = mapper.readTree(line);
                    Object response = handleMessage(node);

                    if (response != null) {
                        String responseStr = mapper.writeValueAsString(response);
                        log.fine("Sending: " + responseStr);
                        synchronized (stdout) {
                            stdout.write(responseStr.getBytes());
                            stdout.write('\n');
                            stdout.flush();
                        }
                    }
                } catch (JsonProcessingException e) {
                    log.warning("JSON parse error: " + e.getMessage());
                    sendError(null, JsonRpcMessage.PARSE_ERROR, "Invalid JSON: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            log.severe("IO error in main loop: " + e.getMessage());
        }
    }

    /**
     * Dispatches a JSON-RPC message to the appropriate handler.
     *
     * <p>Package-accessible so that {@link McpHttpServer} can reuse this
     * dispatch logic without duplicating protocol handling.
     *
     * @param node the parsed JSON message
     * @return the response object, or null for notifications
     */
    Object handleMessage(JsonNode node) {
        if (!node.has("jsonrpc") || !"2.0".equals(node.get("jsonrpc").asText())) {
            return JsonRpcMessage.ErrorResponse.error(
                    getMessageId(node), JsonRpcMessage.INVALID_REQUEST,
                    "Missing or invalid 'jsonrpc' field (must be '2.0')");
        }

        String method = node.has("method") ? node.get("method").asText() : null;
        if (method == null) {
            return JsonRpcMessage.ErrorResponse.error(
                    getMessageId(node), JsonRpcMessage.INVALID_REQUEST,
                    "Missing 'method' field");
        }

        Object id = getMessageId(node);
        JsonNode params = node.get("params");

        log.fine("Handling method: " + method + " (id=" + id + ")");

        return switch (method) {
            case "initialize" -> handleInitialize(id, params);
            case "initialized" -> null;  // Notification, no response
            case "shutdown" -> handleShutdown(id);
            case "notifications/cancelled" -> null;  // Notification, no response
            case "tools/list" -> handleToolsList(id, params);
            case "tools/call" -> handleToolsCall(id, params);
            case "ping" -> JsonRpcMessage.Response.success(id, Map.of());
            default -> {
                if (method.startsWith("notifications/")) {
                    log.fine("Ignoring notification: " + method);
                    yield null;
                }
                log.info("Unknown method: " + method);
                yield JsonRpcMessage.ErrorResponse.error(id, JsonRpcMessage.METHOD_NOT_FOUND,
                        "Unknown method: " + method);
            }
        };
    }

    // -----------------------------------------------------------------------
    // MCP Lifecycle Methods
    // -----------------------------------------------------------------------

    private Object handleInitialize(Object id, JsonNode params) {
        log.info("Client initializing MCP session");

        ObjectNode result = mapper.createObjectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);

        // Server info
        ObjectNode serverInfo = mapper.createObjectNode();
        serverInfo.put("name", serverDisplayName != null ? serverDisplayName : SERVER_NAME);
        serverInfo.put("version", Version.getVersion());
        result.set("serverInfo", serverInfo);

        // Capabilities
        ObjectNode capabilities = mapper.createObjectNode();
        ObjectNode tools = mapper.createObjectNode();
        tools.put("listChanged", false);
        capabilities.set("tools", tools);
        result.set("capabilities", capabilities);

        return JsonRpcMessage.Response.success(id, result);
    }

    private Object handleShutdown(Object id) {
        log.info("Shutdown requested");
        running = false;
        return JsonRpcMessage.Response.success(id, Map.of());
    }

    // -----------------------------------------------------------------------
    // MCP Tools Methods
    // -----------------------------------------------------------------------

    private Object handleToolsList(Object id, JsonNode params) {
        ArrayNode toolsArray = mapper.createArrayNode();

        // Tool: search
        toolsArray.add(createToolDefinition(
                "search",
                "Search the pre-indexed codebase across all file types (code, docs, videos, PDFs). " +
                        "Faster than Grep for discovery: sub-second results regardless of codebase size. " +
                        "Unlike Grep, matches on semantic fields (summaries, headings, keywords) not just " +
                        "raw text — finds conceptually related files even without exact string matches. " +
                        "Use this INSTEAD OF Grep when discovering an unfamiliar area of the codebase " +
                        "or when you do not know which files contain what you need. " +
                        "Fall back to Grep for exact string/regex matching on known file locations, " +
                        "or when the answer is already in your context.",
                createSearchSchema()
        ));

        // Tool: relate
        toolsArray.add(createToolDefinition(
                "relate",
                "Show ALL bidirectional relationships for a file — every import, every caller, " +
                        "every reference across the entire codebase. Pre-computed and instant. " +
                        "Use this INSTEAD OF Grep when finding callers or dependents of a class or file: " +
                        "more complete because it understands import relationships, not just string matches. " +
                        "Returns both what this file depends on and what depends on it.",
                createRelateSchema()
        ));

        // Tool: graph
        toolsArray.add(createToolDefinition(
                "graph",
                "Generate architecture graph showing modules, dependencies, and cross-repo relationships, " +
                        "including doc/filename co-mentions, not just code imports. " +
                        "Returns Mermaid, DOT, or structured JSON. " +
                        "Use for understanding system architecture at a glance.",
                createGraphSchema()
        ));

        // Tool: stats
        toolsArray.add(createToolDefinition(
                "stats",
                "Get workspace statistics: file counts by type, index size, health status, " +
                        "and last scan time. Use to verify workspace is indexed and healthy.",
                createStatsSchema()
        ));

        // Tool: ask
        toolsArray.add(createToolDefinition(
                "ask",
                "Ask questions about the codebase using AI. Searches the Synthesis index for " +
                        "relevant files, builds context, and generates an answer with file citations. " +
                        "Set ground=true to verify each claim against loaded context (fail-closed grounding). " +
                        "Requires an AI provider API key (e.g. ANTHROPIC_API_KEY or DEEPSEEK_API_KEY).",
                createAskSchema()
        ));

        // Tool: enrich
        toolsArray.add(createToolDefinition(
                "enrich",
                "Generate .synthesis.md companion files for binary assets (images, videos, PDFs, audio). " +
                        "Makes binary content searchable by extracting metadata, text, and AI descriptions. " +
                        "Run with filePath for single file or without for batch mode.",
                createEnrichSchema()
        ));

        // Tool: explain
        toolsArray.add(createToolDefinition(
                "explain",
                "AI-powered explanation of files, directories, or architectural patterns. " +
                        "Generates comprehensive explanations with code references and context. " +
                        "Pass a file path, directory path, or pattern name. Requires an AI provider API key (e.g. ANTHROPIC_API_KEY or DEEPSEEK_API_KEY).",
                createExplainSchema()
        ));

        // Tool: summary
        toolsArray.add(createToolDefinition(
                "summary",
                "Generate executive summary of the codebase with AI-enhanced analysis. " +
                        "Choose detail level (executive/manager/developer) and role perspective " +
                        "(architect/security/devops/etc). Results are cached for instant retrieval. " +
                        "Use this to quickly understand codebase health, risks, and priorities.",
                createSummarySchema()
        ));


        // Tool: changelog
        toolsArray.add(createToolDefinition(
                "changelog",
                "Show workspace change history. Returns added, modified, and deleted files " +
                        "with significance classification. Use to understand what changed recently.",
                createChangelogSchema()
        ));

        // Tool: report
        toolsArray.add(createToolDefinition(
                "report",
                "Generate AI-powered business reports. Topics: weekly executive, pipeline status, " +
                        "activities, decisions. Target audiences: CEO, board, investor. " +
                        "Requires an AI provider API key (e.g. ANTHROPIC_API_KEY or DEEPSEEK_API_KEY).",
                createReportSchema()
        ));

        // Tool: health
        toolsArray.add(createToolDefinition(
                "health",
                "Run workspace structural health audit. Checks for phantom paths, build artifacts, " +
                        "empty directories, and loose root files. Returns a health score (0-100) and grade.",
                createHealthSchema()
        ));

        // Tool: security
        toolsArray.add(createToolDefinition(
                "security",
                "Security analysis findings for the workspace. Shows vulnerability counts by severity " +
                        "(HIGH/MEDIUM/LOW/INFO), including both traditional and agentic security signals. " +
                        "Use --refresh to re-scan.",
                createSecuritySchema()
        ));

        // Tool: impact
        toolsArray.add(createToolDefinition(
                "impact",
                "Find every file that would be affected if a given file changes — the full " +
                        "transitive blast radius. Use this INSTEAD OF manually running Grep for usages " +
                        "then following each reference chain. Returns the complete set of transitively " +
                        "dependent files in a single call, ranked by proximity to the change point.",
                createImpactSchema()
        ));

        // Tool: export
        toolsArray.add(createToolDefinition(
                "export",
                "Export the workspace index as Markdown, JSON, KCP, architecture doc, or onboarding guide. " +
                        "Useful for sharing workspace overviews, generating AI context, or creating documentation.",
                createExportSchema()
        ));


        // ---------------------------------------------------------------
        // Group 1: Analysis tools
        // ---------------------------------------------------------------

        // Tool: analyze
        toolsArray.add(createToolDefinition(
                "analyze",
                "Run comprehensive workspace analysis. Returns file type distribution, " +
                        "complexity metrics, and structural overview. Use to understand a codebase quickly.",
                createWorkspaceOnlySchema()
        ));

        // Tool: insights
        toolsArray.add(createToolDefinition(
                "insights",
                "Generate codebase insights: patterns, anomalies, improvement suggestions. " +
                        "Higher-level than analyze — focuses on actionable observations.",
                createWorkspaceOnlySchema()
        ));

        // Tool: perspectives
        toolsArray.add(createToolDefinition(
                "perspectives",
                "Answer a question about the codebase from multiple generic perspectives " +
                        "(feasibility, impact, risk, etc.) — for named role perspectives, use 'summary'. " +
                        "Requires an AI provider API key (e.g. ANTHROPIC_API_KEY or DEEPSEEK_API_KEY).",
                createPerspectivesSchema()
        ));

        // Tool: research
        toolsArray.add(createToolDefinition(
                "research",
                "Deep research into a codebase topic. Searches index, follows references, " +
                        "and synthesizes a comprehensive answer. Requires an AI provider API key (e.g. ANTHROPIC_API_KEY or DEEPSEEK_API_KEY).",
                createResearchSchema()
        ));

        // Tool: architecture
        toolsArray.add(createToolDefinition(
                "architecture",
                "Architecture intelligence: detect anti-patterns, coupling issues, dead code, " +
                        "missing docs, and test-coverage gaps.",
                createWorkspaceOnlySchema()
        ));

        // Tool: code-graph
        toolsArray.add(createToolDefinition(
                "code-graph",
                "Code-level architecture and dependency graph analysis. Returns the full module " +
                        "dependency graph, architectural layers, circular dependency detection, instability " +
                        "metrics, and quality violations. Use this FIRST when asked about architecture, " +
                        "module structure, package dependencies, or design violations — replaces dozens " +
                        "of manual Grep/Read/Bash calls with a single pre-computed analysis.",
                createCodeGraphSchema()
        ));

        // ---------------------------------------------------------------
        // Group 2: Workspace intelligence tools
        // ---------------------------------------------------------------

        // Tool: describe
        toolsArray.add(createToolDefinition(
                "describe",
                "Describe a directory within the workspace — file paths are not supported and " +
                        "will error. Without a path, describes the workspace root. " +
                        "Returns purpose, contents, and key observations.",
                createDescribeSchema()
        ));

        // Tool: knowledge-graph
        toolsArray.add(createToolDefinition(
                "knowledge-graph",
                "Build and display a knowledge graph of concepts, entities, and relationships " +
                        "extracted from the workspace. Use to understand domain model and connections.",
                createKnowledgeGraphSchema()
        ));

        // Tool: structure
        toolsArray.add(createToolDefinition(
                "structure",
                "Knowledge-graph structural report: orphaned files, fragmentation, and coverage " +
                        "gaps — not a directory tree view.",
                createWorkspaceOnlySchema()
        ));

        // Tool: evolution
        toolsArray.add(createToolDefinition(
                "evolution",
                "Classify directories by their current .synthesis.md snapshot (Growing/Starving/" +
                        "Bootstrapping/Drifting/Satisfied) — a point-in-time heuristic, not a " +
                        "trend/churn report (see 'hotspots' for churn).",
                createWorkspaceOnlySchema()
        ));

        // Tool: scatter
        toolsArray.add(createToolDefinition(
                "scatter",
                "Detect the same client/product/entity name scattered across multiple directories " +
                        "— business-entity fragmentation, not code duplication.",
                createWorkspaceOnlySchema()
        ));

        // Tool: naming
        toolsArray.add(createToolDefinition(
                "naming",
                "Analyze directory-naming conventions across the workspace (not source-code " +
                        "identifiers). Detects inconsistencies and suggests improvements.",
                createWorkspaceOnlySchema()
        ));

        // Tool: upcoming
        toolsArray.add(createToolDefinition(
                "upcoming",
                "Show upcoming tasks and deadlines from a user-maintained UPCOMING.md plus " +
                        "auto-scanned 'next actions' in indexed docs. Does not scan code comments.",
                createWorkspaceOnlySchema()
        ));

        // Tool: status
        toolsArray.add(createToolDefinition(
                "status",
                "Show current workspace status: index freshness, pending changes, scan state, " +
                        "and configuration summary.",
                createWorkspaceOnlySchema()
        ));

        // Tool: mcp-stats
        toolsArray.add(createToolDefinition(
                "mcp-stats",
                "Show 'search'-tool usage statistics: query count, zero-result rate, and latency. " +
                        "Other MCP tools are not logged; no error-rate metric exists. " +
                        "Reads the global MCP query log.",
                createMcpStatsSchema()
        ));

        // ---------------------------------------------------------------
        // Group 3: Change tracking tools
        // ---------------------------------------------------------------

        // Tool: diff
        toolsArray.add(createToolDefinition(
                "diff",
                "Show changed files between two git refs. Requires a ref RANGE in 'old..new' " +
                        "form (e.g. main..HEAD, HEAD~1..HEAD, v1.0..v2.0) — a bare single ref " +
                        "like 'HEAD~1' is rejected. Groups results by change type " +
                        "(added/modified/deleted/renamed).",
                createDiffSchema()
        ));

        // Tool: changed
        toolsArray.add(createToolDefinition(
                "changed",
                "List files changed since a date or duration (e.g. '2026-02-20' or '7d') — " +
                        "a flat list, not grouped by change type. The type filter selects file " +
                        "category (code/doc), not git change type.",
                createChangedSchema()
        ));

        // Tool: track
        toolsArray.add(createToolDefinition(
                "track",
                "Track file movements using hash-based detection. Shows files that were moved " +
                        "or renamed, with an audit trail.",
                createWorkspaceOnlySchema()
        ));

        // ---------------------------------------------------------------
        // Group 4: Discovery & validation tools
        // ---------------------------------------------------------------

        // Tool: which
        toolsArray.add(createToolDefinition(
                "which",
                "Find which file(s) match a pattern, by filename — searches every discovered " +
                        "workspace on the system, not just the current one. Not a symbol resolver.",
                createWhichSchema()
        ));

        // Tool: discover
        toolsArray.add(createToolDefinition(
                "discover",
                "Scan for unindexed git repositories in configured search paths and suggest " +
                        "workspaces to initialize.",
                createWorkspaceOnlySchema()
        ));

        // Tool: validate
        toolsArray.add(createToolDefinition(
                "validate",
                "Skill/doc-vs-code drift detection: stale references, coverage gaps, false claims, " +
                        "untested code — not a filesystem/link/config integrity check.",
                createWorkspaceOnlySchema()
        ));

        // Tool: metrics
        toolsArray.add(createToolDefinition(
                "metrics",
                "MCP tool-usage telemetry: invocation counts, latency, success rate, and search " +
                        "performance — not codebase quality metrics.",
                createWorkspaceOnlySchema()
        ));

        // Tool: trace
        toolsArray.add(createToolDefinition(
                "trace",
                "Trace the call chain or dependency path between two classes, files, or symbols, " +
                        "showing all intermediate hops. Use this INSTEAD OF manually reading files " +
                        "sequentially to follow execution flow. If you only know the start point, " +
                        "use 'relate' first to discover reachable targets.",
                createTraceSchema()
        ));

        // Tool: cross-repo-deps
        toolsArray.add(createToolDefinition(
                "cross-repo-deps",
                "Analyze cross-repository dependencies across all repos in the workspace. " +
                        "Shows which repos reference which, via file/import/link matching " +
                        "(no version or artifact parsing).",
                createWorkspaceOnlySchema()
        ));

        // Tool: learn
        toolsArray.add(createToolDefinition(
                "learn",
                "Generate business/organizational-context skill files (clients, products, pipeline) " +
                        "from .synthesis/organizations.json — requires 'org scan' first.",
                createWorkspaceOnlySchema()
        ));

        // ---------------------------------------------------------------
        // Group 5: Maintenance tools
        // ---------------------------------------------------------------

        // Tool: maintain
        toolsArray.add(createToolDefinition(
                "maintain",
                "Run full workspace maintenance: re-index changed files, update relations, " +
                        "refresh snapshots, and track movements. Long-running (may take minutes).",
                createWorkspaceOnlySchema()
        ));

        // Tool: scan
        toolsArray.add(createToolDefinition(
                "scan",
                "Scan and index all files in the workspace. Creates or updates the Synthesis index. " +
                        "Run after adding new files or on first setup.",
                createWorkspaceOnlySchema()
        ));
        // Group 6: Session lifecycle tools
        toolsArray.add(createToolDefinition(
                "session_context",
                "Generate compact codebase freshness snapshot for Claude Code session injection. " +
                        "Returns workspace stats, recent changes, and security posture.",
                createSessionContextSchema()
        ));
        toolsArray.add(createToolDefinition(
                "hooks_generate",
                "Generate Claude Code hook configuration JSON that injects Synthesis context at session start. " +
                        "Returns the settings.json hook entry. Always runs in dry-run mode (returns JSON, does not write to disk).",
                createHooksGenerateSchema()
        ));

        // Tool: sessions (episodic memory — Layer 2)
        toolsArray.add(createToolDefinition(
                "sessions",
                "Search and list indexed Claude Code session history (episodic memory). " +
                        "Use action=search with a query to find sessions by content, " +
                        "or action=list to browse recent sessions. " +
                        "Run 'synthesis sessions scan' first to index ~/.claude/projects/.",
                createSessionsSchema()
        ));

        // Episodic memory tools (#371 item 3)
        toolsArray.add(createToolDefinition(
                "remember",
                "Record a hash-pinned episodic memory — a plan or grounded-answer artifact " +
                        "that can be recalled and re-verified later. Content-stripped: never caches " +
                        "unit bytes. Hash-addressed: recording the same artifact twice is idempotent. " +
                        "Use after completing a plan or grounded ask to persist the decision trace.",
                createRememberSchema()
        ));

        toolsArray.add(createToolDefinition(
                "recall",
                "Recall episodic memories by task overlap. Returns hash-pinned artifacts from " +
                        "past plans and grounded answers. Fail-closed: tampered entries are silently " +
                        "dropped. Grounded-answer artifacts are re-verified against current file " +
                        "content — each hash-pinned claim gets a deterministic verdict (no model " +
                        "calls): fresh (file unchanged since grounding), stale (file changed), or " +
                        "unit-missing (file gone). Use before planning to check if a similar task " +
                        "was already resolved — and whether its evidence still holds.",
                createRecallSchema()
        ));

        // Group 7: Agent awareness tools
        toolsArray.add(createToolDefinition(
                "team_context",
                "Get briefing for active Claude Code agent team — tasks, related files, " +
                        "skill recommendations, and conflict warnings. " +
                        "Inject the compact output into an agent's spawn prompt to skip " +
                        "the 40-60% blind retrieval phase at session start. " +
                        "Requires a workspace with a Synthesis index.",
                createTeamContextSchema()
        ));
        toolsArray.add(createToolDefinition(
                "match_skills",
                "Find Claude Code skills relevant to a task description. " +
                        "Reads <skill>/SKILL.md (front matter + body) and flat *.yaml/*.yml files in " +
                        "~/.claude/skills/ (or skills_dir) and ranks skills by " +
                        "relevance using trigger phrases, name/description, and instruction keyword overlap. " +
                        "Use this BEFORE starting a task to discover which skills to load. " +
                        "Returns top-N skills with scores and matched terms.",
                createMatchSkillsSchema()
        ));
        toolsArray.add(createToolDefinition(
                "dispatch",
                "Plan an agent dispatch: given a task description, returns skills to load, " +
                        "files to pre-read, team conflict check, and token estimate. " +
                        "Use before spawning an agent to skip blind retrieval. " +
                        "Composes SkillMatcher + index search + team conflict check in one call. " +
                        "Skill matching has the same flat-YAML-only limit as 'match_skills'.",
                createDispatchSchema()
        ));
        toolsArray.add(createToolDefinition(
                "reflect",
                "Analyze recent Claude Code sessions and update the skill library with discovered " +
                        "patterns. Extracts corrections, explicit rules, domain terms, tool workflows, " +
                        "and workflow steps from session transcripts. Creates or updates skill YAML files.",
                createReflectSchema()
        ));

        // Tool: plan_context (KCP plan-shaped retrieval)
        toolsArray.add(createToolDefinition(
                "plan_context",
                "Return an ORDERED READ PLAN for a task from the workspace's KCP knowledge units, " +
                        "instead of flat search hits. Deterministic RFC-0007 scoring (trigger match 5, " +
                        "intent 3, id/path 1); each planned unit carries a match reason, token estimate, " +
                        "and sha256 hash. Expired/superseded units are skipped with a reason, and an optional " +
                        "token budget greedily caps the plan. Supports SESSION DEDUP via 'known' parameter: " +
                        "pass [{id, sha256}] of units you already hold and unchanged units are returned as " +
                        "compact stubs instead of full entries. Requires indexed knowledge.yaml manifests.",
                createPlanContextSchema()
        ));

        // Tool: bootstrap_context (harness-neutral startup surface)
        toolsArray.add(createToolDefinition(
                "bootstrap_context",
                "Return a harness-neutral startup/context packet for the current workspace. " +
                        "Composes workspace freshness, session context, relevant skills, and key document " +
                        "reading hints into one call. Use this at session start instead of manually composing " +
                        "session_context + match_skills + KCP lookup. " +
                        "Read-only: does not write hooks, skills, or instruction files. " +
                        "Skill matching has the same flat-YAML-only limit as 'match_skills'. " +
                        "Works with Claude Code, pi.dev, Cursor, Codex, and any other MCP-capable harness.",
                createBootstrapContextSchema()
        ));

        ObjectNode result = mapper.createObjectNode();
        result.set("tools", toolsArray);

        return JsonRpcMessage.Response.success(id, result);
    }

    private Object handleToolsCall(Object id, JsonNode params) {
        if (params == null || !params.has("name")) {
            return JsonRpcMessage.ErrorResponse.error(id, JsonRpcMessage.INVALID_PARAMS,
                    "Missing tool 'name' in tools/call request");
        }

        String toolName = params.get("name").asText();
        JsonNode toolArgs = params.has("arguments") ? params.get("arguments") : mapper.createObjectNode();

        log.info("Tool call: " + toolName);

        try {
            ObjectNode toolResult = switch (toolName) {
                case "search" -> toolHandler.handleSearch(toolArgs);
                case "relate" -> toolHandler.handleRelate(toolArgs);
                case "graph" -> toolHandler.handleGraph(toolArgs);
                case "stats" -> toolHandler.handleStats(toolArgs);
                case "ask" -> toolHandler.handleAsk(toolArgs);
                case "enrich" -> toolHandler.handleEnrich(toolArgs);
                case "explain" -> toolHandler.handleExplain(toolArgs);
                case "summary" -> toolHandler.handleSummary(toolArgs);
                case "changelog" -> toolHandler.handleChangelog(toolArgs);
                case "report" -> toolHandler.handleReport(toolArgs);
                case "health" -> toolHandler.handleHealth(toolArgs);
                case "security" -> toolHandler.handleSecurity(toolArgs);
                case "impact" -> toolHandler.handleImpact(toolArgs);
                case "export" -> toolHandler.handleExport(toolArgs);
                // Group 1: Analysis
                case "analyze" -> toolHandler.handleAnalyze(toolArgs);
                case "insights" -> toolHandler.handleInsights(toolArgs);
                case "perspectives" -> toolHandler.handlePerspectives(toolArgs);
                case "research" -> toolHandler.handleResearch(toolArgs);
                case "architecture" -> toolHandler.handleArchitecture(toolArgs);
                case "code-graph" -> toolHandler.handleCodeGraph(toolArgs);
                // Group 2: Workspace intelligence
                case "describe" -> toolHandler.handleDescribe(toolArgs);
                case "knowledge-graph" -> toolHandler.handleKnowledgeGraph(toolArgs);
                case "structure" -> toolHandler.handleStructure(toolArgs);
                case "evolution" -> toolHandler.handleEvolution(toolArgs);
                case "scatter" -> toolHandler.handleScatter(toolArgs);
                case "naming" -> toolHandler.handleNaming(toolArgs);
                case "upcoming" -> toolHandler.handleUpcoming(toolArgs);
                case "status" -> toolHandler.handleStatus(toolArgs);
                case "mcp-stats" -> toolHandler.handleMcpStats(toolArgs);
                // Group 3: Change tracking
                case "diff" -> toolHandler.handleDiff(toolArgs);
                case "changed" -> toolHandler.handleChanged(toolArgs);
                case "track" -> toolHandler.handleTrack(toolArgs);
                // Group 4: Discovery & validation
                case "which" -> toolHandler.handleWhich(toolArgs);
                case "discover" -> toolHandler.handleDiscover(toolArgs);
                case "validate" -> toolHandler.handleValidate(toolArgs);
                case "metrics" -> toolHandler.handleMetrics(toolArgs);
                case "trace" -> toolHandler.handleTrace(toolArgs);
                case "cross-repo-deps" -> toolHandler.handleCrossRepoDeps(toolArgs);
                case "learn" -> toolHandler.handleLearn(toolArgs);
                // Group 5: Maintenance
                case "maintain" -> toolHandler.handleMaintain(toolArgs);
                case "scan" -> toolHandler.handleScan(toolArgs);
                // Group 6: Session lifecycle
                case "session_context" -> toolHandler.handleSessionContext(toolArgs);
                case "hooks_generate" -> toolHandler.handleHooksGenerate(toolArgs);
                case "sessions" -> toolHandler.handleSessions(toolArgs);
                // Episodic memory
                case "remember" -> toolHandler.handleRemember(toolArgs);
                case "recall" -> toolHandler.handleRecall(toolArgs);
                // Group 7: Agent awareness
                case "team_context" -> toolHandler.handleTeamContext(toolArgs);
                case "plan_context" -> toolHandler.handlePlanContext(toolArgs);
                case "match_skills" -> toolHandler.handleMatchSkills(toolArgs);
                case "dispatch" -> toolHandler.handleDispatch(toolArgs);
                case "reflect" -> toolHandler.handleReflect(toolArgs);
                case "bootstrap_context" -> toolHandler.handleBootstrapContext(toolArgs);
                default -> throw new McpToolException(JsonRpcMessage.METHOD_NOT_FOUND,
                        "Unknown tool: " + toolName);
            };

            // Wrap in MCP tool result format
            ObjectNode result = mapper.createObjectNode();
            ArrayNode content = mapper.createArrayNode();
            ObjectNode textContent = mapper.createObjectNode();
            textContent.put("type", "text");
            textContent.put("text", mapper.writerWithDefaultPrettyPrinter().writeValueAsString(toolResult));
            content.add(textContent);
            result.set("content", content);
            result.put("isError", false);

            return JsonRpcMessage.Response.success(id, result);
        } catch (McpToolException e) {
            log.warning("Tool error (" + toolName + "): " + e.getMessage());

            ObjectNode result = mapper.createObjectNode();
            ArrayNode content = mapper.createArrayNode();
            ObjectNode textContent = mapper.createObjectNode();
            textContent.put("type", "text");
            textContent.put("text", "Error: " + e.getMessage());
            content.add(textContent);
            result.set("content", content);
            result.put("isError", true);

            return JsonRpcMessage.Response.success(id, result);
        } catch (Exception e) {
            log.severe("Unexpected error in tool " + toolName + ": " + e.getMessage());
            return JsonRpcMessage.ErrorResponse.error(id, JsonRpcMessage.INTERNAL_ERROR,
                    "Internal error: " + e.getMessage());
        }
    }

    // -----------------------------------------------------------------------
    // Tool Schema Definitions
    // -----------------------------------------------------------------------

    private ObjectNode createToolDefinition(String name, String description, ObjectNode inputSchema) {
        ObjectNode tool = mapper.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);
        tool.set("inputSchema", inputSchema);
        return tool;
    }

    private ObjectNode createSearchSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode query = mapper.createObjectNode();
        query.put("type", "string");
        query.put("description", "Search query (supports Lucene syntax: terms, phrases, booleans, wildcards, field:value)");
        properties.set("query", query);

        ObjectNode fileType = mapper.createObjectNode();
        fileType.put("type", "string");
        ArrayNode enumValues = mapper.createArrayNode();
        for (String t : new String[]{"CODE", "MARKDOWN", "PDF", "VIDEO", "YAML", "JSON", "CONFIG", "IMAGE", "AUDIO", "ALL"}) {
            enumValues.add(t);
        }
        fileType.set("enum", enumValues);
        fileType.put("default", "ALL");
        fileType.put("description", "Filter by file type");
        properties.set("fileType", fileType);

        ObjectNode limit = mapper.createObjectNode();
        limit.put("type", "number");
        limit.put("default", 20);
        limit.put("description", "Maximum number of results (1-200)");
        properties.set("limit", limit);

        ObjectNode previewLength = mapper.createObjectNode();
        previewLength.put("type", "number");
        previewLength.put("default", 300);
        previewLength.put("description",
                "Snippet length in characters (100-3000). Default 300. " +
                "Increase to 1000-2000 to reduce follow-up file reads. " +
                "Excerpt is centred on the matching section, not the file start.");
        properties.set("previewLength", previewLength);

        ObjectNode matchLines = mapper.createObjectNode();
        matchLines.put("type", "number");
        matchLines.put("default", 3);
        matchLines.put("description",
                "Per text hit (code, markdown, yaml, json, config), return up to this many lines " +
                "that contain the query terms, as 'matches': [{line, text}] with 1-based line " +
                "numbers read from the file at query time (0-20, default 3; 0 disables). " +
                "Only the top 20 hits per workspace get matches. " +
                "Use the line numbers to cite or open the file at the right place.");
        properties.set("matchLines", matchLines);

        ObjectNode sort = mapper.createObjectNode();
        sort.put("type", "string");
        ArrayNode sortValues = mapper.createArrayNode();
        sortValues.add("relevance");
        sortValues.add("date_asc");
        sortValues.add("date_desc");
        sort.set("enum", sortValues);
        sort.put("default", "relevance");
        sort.put("description",
                "Order of the returned results. date_asc/date_desc re-orders the hits by the date in " +
                "their markdown front matter (created, date, created_at or updated; shown as " +
                "metadata.date); undated hits follow in relevance order. This does not find the newest " +
                "or oldest document: it only re-orders the top 'limit' relevance hits, so raise limit " +
                "to build a timeline of a topic.");
        properties.set("sort", sort);

        ObjectNode frontMatter = mapper.createObjectNode();
        frontMatter.put("type", "boolean");
        frontMatter.put("default", false);
        frontMatter.put("description",
                "Also return the scalar front matter keys of markdown hits (state, type, title, ...) as " +
                "metadata.frontMatter. Makes the response larger. metadata.date is returned either way.");
        properties.set("frontMatter", frontMatter);

        ObjectNode subWorkspace = mapper.createObjectNode();
        subWorkspace.put("type", "string");
        subWorkspace.put("description", "Filter results by a logical sub-workspace tag configured in " +
                ".synthesis/config.yaml (e.g. a team or module name). This is NOT used to select a " +
                "top-level workspace in multi-workspace mode — use the 'workspace' parameter for that.");
        properties.set("subWorkspace", subWorkspace);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        ObjectNode asOf = mapper.createObjectNode();
        asOf.put("type", "string");
        asOf.put("description", "ISO 8601 date (YYYY-MM-DD) for temporal filtering of KCP knowledge units. " +
                "Only units valid at this date are included. Default: today. " +
                "Use this for point-in-time queries like 'what rules applied on 2022-03-15?'");
        properties.set("as_of", asOf);

        ObjectNode includeAllTemporal = mapper.createObjectNode();
        includeAllTemporal.put("type", "boolean");
        includeAllTemporal.put("default", false);
        includeAllTemporal.put("description", "When true, bypass temporal filtering and return all KCP units " +
                "regardless of validity window. Mutually exclusive with as_of.");
        properties.set("include_all_temporal", includeAllTemporal);

        ObjectNode kcpBoost = mapper.createObjectNode();
        kcpBoost.put("type", "boolean");
        kcpBoost.put("default", true);
        kcpBoost.put("description", "When true (default), boost search results whose paths match KCP " +
                "knowledge units with query-matching triggers. Response includes kcpRouting diagnostics " +
                "showing which results were boosted and why. Set false to disable KCP routing.");
        properties.set("kcp_boost", kcpBoost);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("query");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createRelateSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode filePath = mapper.createObjectNode();
        filePath.put("type", "string");
        filePath.put("description", "File name or path to analyze relationships for");
        properties.set("filePath", filePath);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        ObjectNode format = mapper.createObjectNode();
        format.put("type", "string");
        ArrayNode enumValues = mapper.createArrayNode();
        enumValues.add("json");
        enumValues.add("mermaid");
        format.set("enum", enumValues);
        format.put("default", "json");
        format.put("description", "Output format: json (structured) or mermaid (diagram)");
        properties.set("format", format);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("filePath");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createPlanContextSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode task = mapper.createObjectNode();
        task.put("type", "string");
        task.put("description", "The task or question to plan a read order for");
        properties.set("task", task);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        ObjectNode budget = mapper.createObjectNode();
        budget.put("type", "integer");
        budget.put("description", "Optional max total token estimate to admit (0 or omitted = unlimited)");
        properties.set("budget", budget);

        // Session dedup: caller declares units it already holds (id→sha256)
        ObjectNode known = mapper.createObjectNode();
        known.put("description", "Units the caller already holds for session dedup. " +
                "Units with matching sha256 are returned as compact 'unchanged' stubs " +
                "instead of full plan entries. Accepts array [{id, sha256}] or object {id: sha256}.");
        // oneOf: array or object
        ArrayNode oneOf = mapper.createArrayNode();
        ObjectNode arrayForm = mapper.createObjectNode();
        arrayForm.put("type", "array");
        ObjectNode itemSchema = mapper.createObjectNode();
        itemSchema.put("type", "object");
        ObjectNode itemProps = mapper.createObjectNode();
        ObjectNode idProp = mapper.createObjectNode();
        idProp.put("type", "string");
        itemProps.set("id", idProp);
        ObjectNode shaProp = mapper.createObjectNode();
        shaProp.put("type", "string");
        itemProps.set("sha256", shaProp);
        itemSchema.set("properties", itemProps);
        arrayForm.set("items", itemSchema);
        oneOf.add(arrayForm);
        ObjectNode objectForm = mapper.createObjectNode();
        objectForm.put("type", "object");
        ObjectNode addProps = mapper.createObjectNode();
        addProps.put("type", "string");
        objectForm.set("additionalProperties", addProps);
        oneOf.add(objectForm);
        known.set("oneOf", oneOf);
        properties.set("known", known);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("task");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createGraphSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode mode = mapper.createObjectNode();
        mode.put("type", "string");
        ArrayNode modeEnum = mapper.createArrayNode();
        modeEnum.add("modules");
        modeEnum.add("dependencies");
        modeEnum.add("cross-repo");
        mode.set("enum", modeEnum);
        mode.put("default", "modules");
        mode.put("description", "Graph type: modules (directory-level), dependencies, or cross-repo");
        properties.set("mode", mode);

        ObjectNode format = mapper.createObjectNode();
        format.put("type", "string");
        ArrayNode fmtEnum = mapper.createArrayNode();
        fmtEnum.add("mermaid");
        fmtEnum.add("json");
        fmtEnum.add("dot");
        format.set("enum", fmtEnum);
        format.put("default", "mermaid");
        format.put("description", "Output format");
        properties.set("format", format);

        ObjectNode filter = mapper.createObjectNode();
        filter.put("type", "string");
        filter.put("description", "Filter to specific subsystem, directory, or repository pattern");
        properties.set("filter", filter);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createStatsSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createAskSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode query = mapper.createObjectNode();
        query.put("type", "string");
        query.put("description", "The question to ask about the codebase");
        properties.set("query", query);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        ObjectNode ground = mapper.createObjectNode();
        ground.put("type", "boolean");
        ground.put("description", "When true, verify each claim in the answer against the loaded " +
                "context files (fail-closed grounding). Returns a 'grounding' object with per-claim " +
                "verdicts, sha256-pinned citations, and explicit gaps.");
        properties.set("ground", ground);

        ObjectNode kcpBoost = mapper.createObjectNode();
        kcpBoost.put("type", "boolean");
        kcpBoost.put("default", true);
        kcpBoost.put("description", "When true (default), boost context file selection using KCP " +
                "knowledge unit triggers. Response includes kcpRouting diagnostics when active.");
        properties.set("kcp_boost", kcpBoost);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("query");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createEnrichSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode filePath = mapper.createObjectNode();
        filePath.put("type", "string");
        filePath.put("description", "Path to a specific file to enrich (omit for batch mode)");
        properties.set("filePath", filePath);

        ObjectNode level = mapper.createObjectNode();
        level.put("type", "string");
        ArrayNode levelEnum = mapper.createArrayNode();
        levelEnum.add("basic");
        levelEnum.add("local");
        levelEnum.add("ai");
        level.set("enum", levelEnum);
        level.put("default", "basic");
        level.put("description", "Enrichment level: basic (metadata only), local (with tools), ai (with Claude)");
        properties.set("level", level);

        ObjectNode force = mapper.createObjectNode();
        force.put("type", "boolean");
        force.put("default", false);
        force.put("description", "Force regeneration even if companion file exists");
        properties.set("force", force);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createExplainSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode target = mapper.createObjectNode();
        target.put("type", "string");
        target.put("description", "File path, directory path, or pattern name to explain");
        properties.set("target", target);

        ObjectNode includeContext = mapper.createObjectNode();
        includeContext.put("type", "boolean");
        includeContext.put("default", true);
        includeContext.put("description", "Include related files in the explanation context");
        properties.set("includeContext", includeContext);

        ObjectNode depth = mapper.createObjectNode();
        depth.put("type", "string");
        ArrayNode depthEnum = mapper.createArrayNode();
        depthEnum.add("brief");
        depthEnum.add("standard");
        depthEnum.add("deep");
        depth.set("enum", depthEnum);
        depth.put("default", "standard");
        depth.put("description", "Explanation depth: brief (3-5 sentences), standard (sections), deep (comprehensive)");
        properties.set("depth", depth);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("target");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createSummarySchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode level = mapper.createObjectNode();
        level.put("type", "string");
        ArrayNode levelEnum = mapper.createArrayNode();
        levelEnum.add("executive");
        levelEnum.add("manager");
        levelEnum.add("developer");
        level.set("enum", levelEnum);
        level.put("default", "executive");
        level.put("description", "Detail level: executive (30s overview), manager (5min briefing), developer (technical detail)");
        properties.set("level", level);

        ObjectNode perspective = mapper.createObjectNode();
        perspective.put("type", "string");
        ArrayNode perspectiveEnum = mapper.createArrayNode();
        perspectiveEnum.add("general");
        perspectiveEnum.add("executive");
        perspectiveEnum.add("engineering_manager");
        perspectiveEnum.add("architect");
        perspectiveEnum.add("security");
        perspectiveEnum.add("devops");
        perspectiveEnum.add("product_manager");
        perspectiveEnum.add("developer");
        perspective.set("enum", perspectiveEnum);
        perspective.put("default", "general");
        perspective.put("description", "Role-based perspective for interpreting metrics");
        properties.set("perspective", perspective);

        ObjectNode format = mapper.createObjectNode();
        format.put("type", "string");
        ArrayNode formatEnum = mapper.createArrayNode();
        formatEnum.add("markdown");
        formatEnum.add("json");
        formatEnum.add("terminal");
        format.set("enum", formatEnum);
        format.put("default", "markdown");
        format.put("description", "Output format");
        properties.set("format", format);

        ObjectNode since = mapper.createObjectNode();
        since.put("type", "string");
        since.put("description", "Include recent changes in the AI analysis. " +
                "Supports durations (7d, 24h, 2w, 3m) and ISO dates (2026-01-15). " +
                "Loads changelog data and injects it into the AI prompt. " +
                "Bypasses cache — always generates fresh results.");
        properties.set("since", since);

        ObjectNode noAi = mapper.createObjectNode();
        noAi.put("type", "boolean");
        noAi.put("default", false);
        noAi.put("description", "Skip AI-enhanced summary (faster, metrics-only)");
        properties.set("noAi", noAi);

        ObjectNode noCache = mapper.createObjectNode();
        noCache.put("type", "boolean");
        noCache.put("default", false);
        noCache.put("description", "Skip cache and force fresh generation");
        properties.set("noCache", noCache);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        // No required parameters - all have defaults
        ArrayNode required = mapper.createArrayNode();
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createChangelogSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode since = mapper.createObjectNode();
        since.put("type", "string");
        ArrayNode sinceEnum = mapper.createArrayNode();
        sinceEnum.add("24h");
        sinceEnum.add("7d");
        sinceEnum.add("2w");
        sinceEnum.add("30d");
        since.set("enum", sinceEnum);
        since.put("default", "24h");
        since.put("description", "Time period to look back for changes");
        properties.set("since", since);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createReportSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode topic = mapper.createObjectNode();
        topic.put("type", "string");
        ArrayNode topicEnum = mapper.createArrayNode();
        topicEnum.add("weekly");
        topicEnum.add("pipeline");
        topicEnum.add("activities");
        topicEnum.add("executive");
        topicEnum.add("decisions");
        topic.set("enum", topicEnum);
        topic.put("default", "weekly");
        topic.put("description", "Report topic: weekly (full), pipeline, activities, executive, or decisions");
        properties.set("topic", topic);

        ObjectNode target = mapper.createObjectNode();
        target.put("type", "string");
        ArrayNode targetEnum = mapper.createArrayNode();
        targetEnum.add("ceo");
        targetEnum.add("board");
        targetEnum.add("investor");
        target.set("enum", targetEnum);
        target.put("default", "ceo");
        target.put("description", "Target audience for the report");
        properties.set("target", target);

        ObjectNode period = mapper.createObjectNode();
        period.put("type", "string");
        period.put("default", "1w");
        period.put("description", "Coverage period: 1w, 2w, 1m");
        properties.set("period", period);

        ObjectNode noCache = mapper.createObjectNode();
        noCache.put("type", "boolean");
        noCache.put("default", false);
        noCache.put("description", "Skip cache and force fresh generation");
        properties.set("noCache", noCache);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createHealthSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createSecuritySchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode severity = mapper.createObjectNode();
        severity.put("type", "string");
        ArrayNode severityEnum = mapper.createArrayNode();
        severityEnum.add("HIGH");
        severityEnum.add("MEDIUM");
        severityEnum.add("LOW");
        severityEnum.add("INFO");
        severity.set("enum", severityEnum);
        severity.put("description", "Filter findings by severity level");
        properties.set("severity", severity);

        ObjectNode refresh = mapper.createObjectNode();
        refresh.put("type", "boolean");
        refresh.put("default", false);
        refresh.put("description", "Re-run security analysis before returning results");
        properties.set("refresh", refresh);

        ObjectNode format = mapper.createObjectNode();
        format.put("type", "string");
        ArrayNode formatEnum = mapper.createArrayNode();
        formatEnum.add("summary");
        formatEnum.add("json");
        format.set("enum", formatEnum);
        format.put("default", "summary");
        format.put("description", "Output format: summary (counts) or json (full findings)");
        properties.set("format", format);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createImpactSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode filePath = mapper.createObjectNode();
        filePath.put("type", "string");
        filePath.put("description", "File path or class name to analyze change impact for");
        properties.set("filePath", filePath);

        ObjectNode depth = mapper.createObjectNode();
        depth.put("type", "number");
        depth.put("default", 3);
        depth.put("description", "Maximum transitive dependency depth (1-10, default 3)");
        properties.set("depth", depth);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("filePath");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createExportSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode format = mapper.createObjectNode();
        format.put("type", "string");
        ArrayNode formatEnum = mapper.createArrayNode();
        formatEnum.add("markdown");
        formatEnum.add("json");
        formatEnum.add("kcp");
        formatEnum.add("architecture-doc");
        formatEnum.add("onboarding-guide");
        format.set("enum", formatEnum);
        format.put("default", "markdown");
        format.put("description", "Export format: markdown, json, kcp, architecture-doc, or onboarding-guide");
        properties.set("format", format);

        ObjectNode fileType = mapper.createObjectNode();
        fileType.put("type", "string");
        fileType.put("description", "Filter by file type (e.g., CODE, MARKDOWN, YAML, PDF)");
        properties.set("fileType", fileType);

        ObjectNode limit = mapper.createObjectNode();
        limit.put("type", "number");
        limit.put("default", 1000);
        limit.put("description", "Maximum number of entries to export (1-50000)");
        properties.set("limit", limit);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    // -----------------------------------------------------------------------

    // -----------------------------------------------------------------------
    // New Tool Schema Definitions (Groups 1-5)
    // -----------------------------------------------------------------------

    /**
     * Schema for tools that only need an optional workspace parameter.
     * Used by: analyze, insights, architecture, knowledge-graph, structure,
     * evolution, scatter, naming, upcoming, status, track, discover, validate,
     * metrics, cross-repo-deps, learn, maintain, scan.
     */
    private ObjectNode createSessionContextSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode since = mapper.createObjectNode();
        since.put("type", "string");
        since.put("default", "24h");
        since.put("description", "How far back to look for changes (e.g., 1h, 24h, 7d, 2w)");
        properties.set("since", since);

        ObjectNode compact = mapper.createObjectNode();
        compact.put("type", "boolean");
        compact.put("default", true);
        compact.put("description", "Single-line output for hook injection (default true)");
        properties.set("compact", compact);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);
        return schema;
    }

    private ObjectNode createHooksGenerateSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode type = mapper.createObjectNode();
        type.put("type", "string");
        ArrayNode typeEnum = mapper.createArrayNode();
        typeEnum.add("UserPromptSubmit");
        typeEnum.add("PreToolUse");
        type.set("enum", typeEnum);
        type.put("default", "UserPromptSubmit");
        type.put("description", "Hook type: UserPromptSubmit (default) or PreToolUse");
        properties.set("type", type);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);
        return schema;
    }

    private ObjectNode createRememberSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode task = mapper.createObjectNode();
        task.put("type", "string");
        task.put("description", "The task this artifact answered or planned for — the recall matching key");
        properties.set("task", task);

        ObjectNode artifact = mapper.createObjectNode();
        artifact.put("description", "The content-stripped artifact (plan or grounded-answer JSON)");
        properties.set("artifact", artifact);

        ObjectNode kind = mapper.createObjectNode();
        kind.put("type", "string");
        ArrayNode kindEnum = mapper.createArrayNode();
        kindEnum.add("plan");
        kindEnum.add("grounded-answer");
        kind.set("enum", kindEnum);
        kind.put("description", "Memory kind: plan or grounded-answer (default: plan)");
        properties.set("kind", kind);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace scope (optional)");
        properties.set("workspace", workspace);

        ObjectNode manifestSource = mapper.createObjectNode();
        manifestSource.put("type", "string");
        manifestSource.put("description", "Manifest file path for provenance (optional)");
        properties.set("manifestSource", manifestSource);

        ObjectNode manifestSha = mapper.createObjectNode();
        manifestSha.put("type", "string");
        manifestSha.put("description", "Manifest sha256 for provenance (optional)");
        properties.set("manifestSha", manifestSha);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("task");
        required.add("artifact");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createRecallSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode task = mapper.createObjectNode();
        task.put("type", "string");
        task.put("description", "The task to recall past episodes for (matched by lexical overlap)");
        properties.set("task", task);

        ObjectNode limit = mapper.createObjectNode();
        limit.put("type", "integer");
        limit.put("default", 5);
        limit.put("description", "Maximum number of memories to return (default 5)");
        properties.set("limit", limit);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace root for re-verifying grounded claim pins when " +
                "a memory has no recorded workspace (optional; defaults to the server's primary " +
                "workspace)");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("task");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createSessionsSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode action = mapper.createObjectNode();
        action.put("type", "string");
        ArrayNode actionEnum = mapper.createArrayNode();
        actionEnum.add("search");
        actionEnum.add("list");
        action.set("enum", actionEnum);
        action.put("description", "Action: search (FTS query) or list (recent sessions)");
        properties.set("action", action);

        ObjectNode query = mapper.createObjectNode();
        query.put("type", "string");
        query.put("description", "FTS search query (for action=search)");
        properties.set("query", query);

        ObjectNode project = mapper.createObjectNode();
        project.put("type", "string");
        project.put("description", "Filter by project directory substring (optional, for action=list)");
        properties.set("project", project);

        ObjectNode since = mapper.createObjectNode();
        since.put("type", "string");
        since.put("description", "Duration filter e.g. 7d, 30d (optional, for action=list)");
        properties.set("since", since);

        ObjectNode limit = mapper.createObjectNode();
        limit.put("type", "integer");
        limit.put("default", 10);
        limit.put("description", "Maximum number of results (default 10)");
        properties.set("limit", limit);

        ObjectNode includeSubagents = mapper.createObjectNode();
        includeSubagents.put("type", "boolean");
        includeSubagents.put("default", false);
        includeSubagents.put("description",
                "Include subagent sessions in listing (default false for list, always true for search)");
        properties.set("includeSubagents", includeSubagents);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("action");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createWorkspaceOnlySchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createKnowledgeGraphSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        ObjectNode filter = mapper.createObjectNode();
        filter.put("type", "string");
        filter.put("description", "Scope the graph to a specific subsystem, directory, or repository pattern. " +
                "Recommended for large workspaces to avoid token-limit errors. " +
                "Example: \"src/components\", \"eXOReaction\", \"Cantara\"");
        properties.set("filter", filter);

        ObjectNode format = mapper.createObjectNode();
        format.put("type", "string");
        ArrayNode formatEnum = mapper.createArrayNode();
        formatEnum.add("mermaid");
        formatEnum.add("json");
        formatEnum.add("dot");
        format.set("enum", formatEnum);
        format.put("description", "Output format: mermaid (diagram), json (structured), dot (Graphviz). Defaults to mermaid.");
        properties.set("format", format);

        schema.set("properties", properties);
        return schema;
    }

    private ObjectNode createPerspectivesSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode question = mapper.createObjectNode();
        question.put("type", "string");
        question.put("description", "Question to answer from multiple role perspectives");
        properties.set("question", question);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("question");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createResearchSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode query = mapper.createObjectNode();
        query.put("type", "string");
        query.put("description", "Research query to investigate in the codebase");
        properties.set("query", query);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("query");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createCodeGraphSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode subcommand = mapper.createObjectNode();
        subcommand.put("type", "string");
        ArrayNode subEnum = mapper.createArrayNode();
        subEnum.add("");
        subEnum.add("describe");
        subEnum.add("health");
        subEnum.add("gaps");
        subEnum.add("security");
        subcommand.set("enum", subEnum);
        subcommand.put("default", "");
        subcommand.put("description", "Subcommand: describe (overview), health (quality), gaps (coverage), security (vuln paths)");
        properties.set("subcommand", subcommand);

        ObjectNode flags = mapper.createObjectNode();
        flags.put("type", "string");
        flags.put("description", "Optional extra flags (e.g., '--cycles --hotspots')");
        properties.set("flags", flags);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createDescribeSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode path = mapper.createObjectNode();
        path.put("type", "string");
        path.put("description", "File or directory path to describe (defaults to workspace root)");
        properties.set("path", path);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createMcpStatsSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();
        // No parameters needed — reads global log

        schema.set("properties", properties);

        return schema;
    }

    private ObjectNode createDiffSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode ref = mapper.createObjectNode();
        ref.put("type", "string");
        ref.put("description", "Git ref range in 'old..new' form (e.g., 'main..HEAD', " +
                "'HEAD~1..HEAD', '<sha>..HEAD'). A bare single ref is rejected.");
        properties.set("ref", ref);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("ref");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createChangedSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode since = mapper.createObjectNode();
        since.put("type", "string");
        since.put("description", "Date (e.g., '2026-02-20') or duration (e.g., '7d', '24h', '2w')");
        properties.set("since", since);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("since");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createWhichSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode pattern = mapper.createObjectNode();
        pattern.put("type", "string");
        pattern.put("description", "Class name, function name, or file path pattern to locate");
        properties.set("pattern", pattern);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("pattern");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createTraceSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");

        ObjectNode properties = mapper.createObjectNode();

        ObjectNode from = mapper.createObjectNode();
        from.put("type", "string");
        from.put("description", "Source file or symbol to trace from");
        properties.set("from", from);

        ObjectNode to = mapper.createObjectNode();
        to.put("type", "string");
        to.put("description", "Target file or symbol to trace to");
        properties.set("to", to);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("from");
        required.add("to");
        schema.set("required", required);

        return schema;
    }
    private ObjectNode createBootstrapContextSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode task = mapper.createObjectNode();
        task.put("type", "string");
        task.put("description", "Optional task description to tailor skill and document recommendations");
        properties.set("task", task);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path (defaults to server's configured workspace)");
        properties.set("workspace", workspace);

        ObjectNode skillsDir = mapper.createObjectNode();
        skillsDir.put("type", "string");
        skillsDir.put("description", "Skills directory path (default: ~/.claude/skills/)");
        properties.set("skills_dir", skillsDir);

        ObjectNode compact = mapper.createObjectNode();
        compact.put("type", "boolean");
        compact.put("default", true);
        compact.put("description", "Return compact summaries suitable for prompt injection");
        properties.set("compact", compact);

        ObjectNode topSkills = mapper.createObjectNode();
        topSkills.put("type", "integer");
        topSkills.put("default", 5);
        topSkills.put("description", "Number of skills to recommend (default: 5)");
        properties.set("top_skills", topSkills);

        ObjectNode topKcp = mapper.createObjectNode();
        topKcp.put("type", "integer");
        topKcp.put("default", 5);
        topKcp.put("description", "Number of key docs / KCP units to include (default: 5)");
        properties.set("top_kcp_units", topKcp);

        schema.set("properties", properties);
        return schema;
    }

    // Utility Methods
    // -----------------------------------------------------------------------

    private Object getMessageId(JsonNode node) {
        if (!node.has("id") || node.get("id").isNull()) return null;
        JsonNode idNode = node.get("id");
        if (idNode.isNumber()) return idNode.asLong();
        return idNode.asText();
    }

    private void sendError(Object id, int code, String message) {
        try {
            String response = mapper.writeValueAsString(
                    JsonRpcMessage.ErrorResponse.error(id, code, message));
            synchronized (stdout) {
                stdout.write(response.getBytes());
                stdout.write('\n');
                stdout.flush();
            }
        } catch (IOException e) {
            log.severe("Failed to send error response: " + e.getMessage());
        }
    }

    /**
     * Sets up logging to a file (not stdout, which is used for JSON-RPC protocol).
     */
    private Logger setupLogging() {
        Logger logger = Logger.getLogger("io.exoreaction.synthesis.mcp");

        try {
            Path logDir = Path.of(System.getProperty("user.home"), ".synthesis", "logs");
            java.nio.file.Files.createDirectories(logDir);

            FileHandler fileHandler = new FileHandler(
                    logDir.resolve("mcp-server.log").toString(),
                    5_000_000, 3, true);  // 5MB, 3 files, append
            fileHandler.setFormatter(new SimpleFormatter());
            logger.addHandler(fileHandler);

            // Remove console handler (would interfere with JSON-RPC on stdout)
            Logger rootLogger = Logger.getLogger("");
            for (Handler handler : rootLogger.getHandlers()) {
                if (handler instanceof ConsoleHandler) {
                    rootLogger.removeHandler(handler);
                }
            }

            logger.setUseParentHandlers(false);
        } catch (Exception e) {
            // If we can't set up file logging, use stderr
            System.err.println("Warning: Could not set up file logging: " + e.getMessage());
            Handler stderrHandler = new StreamHandler(System.err, new SimpleFormatter()) {
                @Override
                public synchronized void publish(LogRecord record) {
                    super.publish(record);
                    flush();
                }
            };
            logger.addHandler(stderrHandler);
            logger.setUseParentHandlers(false);
        }

        return logger;
    }

    private static void printHelp() {
        System.err.println("Synthesis MCP Server v" + Version.getVersion());
        System.err.println();
        System.err.println("Usage: synthesis-mcp-server [OPTIONS]");
        System.err.println();
        System.err.println("Options:");
        System.err.println("  --workspace, -w <path>     Single workspace root directory (default: current dir)");
        System.err.println("  --workspaces <p1,p2,...>    Multiple workspace paths (comma-separated)");
        System.err.println("  --name <name>              Display name for this MCP server");
        System.err.println("  --http-port <port>         Enable HTTP transport on the given port (in addition to stdio)");
        System.err.println("  --http-host <address>      Address the HTTP transport binds to (default: 127.0.0.1).");
        System.err.println("                             The HTTP tools have no authentication: do not bind to");
        System.err.println("                             0.0.0.0 or a LAN address on an untrusted network");
        System.err.println("  --log-level <level>        Logging level: FINE, INFO, WARNING, SEVERE");
        System.err.println("  --version, -v              Print version and exit");
        System.err.println("  --help, -h                 Print this help and exit");
        System.err.println();
        System.err.println("MCP Protocol: JSON-RPC 2.0 over stdio");
        System.err.println("Tools: search, relate, graph, stats, ask, enrich, explain");
        System.err.println();
        System.err.println("Single workspace (~/.claude/config.json):");
        System.err.println("  {");
        System.err.println("    \"mcpServers\": {");
        System.err.println("      \"synthesis\": {");
        System.err.println("        \"command\": \"synthesis-mcp-server\",");
        System.err.println("        \"args\": [\"--workspace\", \"/path/to/project\"]");
        System.err.println("      }");
        System.err.println("    }");
        System.err.println("  }");
        System.err.println();
        System.err.println("Multi-workspace (unified source server):");
        System.err.println("  {");
        System.err.println("    \"mcpServers\": {");
        System.err.println("      \"synthesis-source\": {");
        System.err.println("        \"command\": \"synthesis-mcp-server\",");
        System.err.println("        \"args\": [\"--workspaces\", \"/src/a,/src/b,/src/c\", \"--name\", \"source\"]");
        System.err.println("      }");
        System.err.println("    }");
        System.err.println("  }");
    }

    private ObjectNode createTeamContextSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode teamName = mapper.createObjectNode();
        teamName.put("type", "string");
        teamName.put("description", "Team name (auto-detects if only one team exists in ~/.claude/teams/)");
        properties.set("team_name", teamName);

        ObjectNode compact = mapper.createObjectNode();
        compact.put("type", "boolean");
        compact.put("default", false);
        compact.put("description", "Return single-paragraph summary for Agent prompt injection");
        properties.set("compact", compact);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);
        return schema;
    }

    private ObjectNode createMatchSkillsSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode query = mapper.createObjectNode();
        query.put("type", "string");
        query.put("description", "Task description to match skills against");
        properties.set("query", query);

        ObjectNode top = mapper.createObjectNode();
        top.put("type", "integer");
        top.put("default", 5);
        top.put("description", "Number of results to return (default 5)");
        properties.set("top", top);

        ObjectNode skillsDir = mapper.createObjectNode();
        skillsDir.put("type", "string");
        skillsDir.put("description", "Skills directory path (default: ~/.claude/skills/)");
        properties.set("skills_dir", skillsDir);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("query");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createDispatchSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode query = mapper.createObjectNode();
        query.put("type", "string");
        query.put("description", "Task description for the agent to work on");
        properties.set("query", query);

        ObjectNode topSkills = mapper.createObjectNode();
        topSkills.put("type", "integer");
        topSkills.put("default", 3);
        topSkills.put("description", "Number of skills to recommend (default 3)");
        properties.set("top_skills", topSkills);

        ObjectNode topFiles = mapper.createObjectNode();
        topFiles.put("type", "integer");
        topFiles.put("default", 5);
        topFiles.put("description", "Number of related files to include (default 5)");
        properties.set("top_files", topFiles);

        ObjectNode skillsDir = mapper.createObjectNode();
        skillsDir.put("type", "string");
        skillsDir.put("description", "Skills directory path (default: ~/.claude/skills/)");
        properties.set("skills_dir", skillsDir);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        ArrayNode required = mapper.createArrayNode();
        required.add("query");
        schema.set("required", required);

        return schema;
    }

    private ObjectNode createReflectSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = mapper.createObjectNode();

        ObjectNode since = mapper.createObjectNode();
        since.put("type", "string");
        since.put("default", "7d");
        since.put("description", "How far back to analyze sessions (e.g. '7d', '24h', '30d')");
        properties.set("since", since);

        ObjectNode skillsDir = mapper.createObjectNode();
        skillsDir.put("type", "string");
        skillsDir.put("description", "Skills directory path (default: ~/.claude/skills/)");
        properties.set("skills_dir", skillsDir);

        ObjectNode dryRun = mapper.createObjectNode();
        dryRun.put("type", "boolean");
        dryRun.put("default", false);
        dryRun.put("description", "Preview changes without writing files");
        properties.set("dry_run", dryRun);

        ObjectNode maxNew = mapper.createObjectNode();
        maxNew.put("type", "integer");
        maxNew.put("default", 5);
        maxNew.put("description", "Maximum number of new skills to create (default 5)");
        properties.set("max_new", maxNew);

        ObjectNode minConfidence = mapper.createObjectNode();
        minConfidence.put("type", "number");
        minConfidence.put("default", 0.3);
        minConfidence.put("description", "Minimum confidence threshold (0.0 - 1.0, default 0.3)");
        properties.set("min_confidence", minConfidence);

        ObjectNode workspace = mapper.createObjectNode();
        workspace.put("type", "string");
        workspace.put("description", "Workspace path or registered workspace name (in multi-workspace mode). " +
                "Accepts an absolute path, a directory basename, or a workspace name from .synthesis/config.yaml. " +
                "Defaults to the server's primary configured workspace.");
        properties.set("workspace", workspace);

        schema.set("properties", properties);

        return schema;
    }
}
