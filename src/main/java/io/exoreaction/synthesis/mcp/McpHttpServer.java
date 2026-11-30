package io.exoreaction.synthesis.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * Embedded HTTP transport for the Synthesis MCP server (issue #260).
 *
 * <p>Starts a lightweight HTTP server using the JDK built-in
 * {@link com.sun.net.httpserver.HttpServer} (zero new dependencies).
 * All MCP tool requests arrive as HTTP POST to {@code /mcp}; the body
 * must be a JSON-RPC 2.0 object exactly as used over stdio.
 *
 * <p>Two endpoints are exposed:
 * <ul>
 *   <li>{@code POST /mcp} — JSON-RPC 2.0 request/response</li>
 *   <li>{@code GET  /health} — returns {@code {"status":"ok"}}</li>
 * </ul>
 *
 * <p>Design principle: {@link #handleMcp} delegates directly to
 * {@link SynthesisMCPServer#handleMessage(JsonNode)}, the same dispatch
 * method used by the stdio loop.  No protocol logic is duplicated.
 *
 * <p>Usage:
 * <pre>
 *   synthesis-mcp-server --workspace /path/to/ws --http-port 8765
 *
 *   curl -s -X POST http://localhost:8765/mcp \
 *     -H "Content-Type: application/json" \
 *     -d '{"jsonrpc":"2.0","id":1,"method":"tools/call",
 *          "params":{"name":"search","arguments":{"query":"hazelcast"}}}'
 * </pre>
 *
 * <p>Security: the server has no authentication, so by default it binds to the
 * loopback address only ({@value #DEFAULT_HOST}, plus {@code ::1} on the same port when
 * IPv6 is available, so clients that resolve {@code localhost} to IPv6 first still connect).
 * A different interface must be asked for explicitly with {@code --http-host}.
 * Any local process (including a page served by another local dev server) can still
 * reach the tools; loopback binding protects against the network, not the machine. Following the MCP Streamable HTTP
 * security guidance, every request is also checked before it is dispatched:
 * <ul>
 *   <li>a request with an {@code Origin} header is refused (403) unless the origin is
 *       a loopback origin, so a web page the user visits cannot drive the tools;</li>
 *   <li>while bound to loopback, a request whose {@code Host} header is not a loopback
 *       name is refused (403), which blocks DNS-rebinding attacks.</li>
 * </ul>
 * CORS headers are sent only for an allowed loopback origin, never as {@code *}.
 *
 * @author Thor Henning Hetland / eXOReaction
 */
public class McpHttpServer {

    private static final String HEALTH_RESPONSE = "{\"status\":\"ok\"}";
    private static final String FORBIDDEN_RESPONSE = "{\"error\":\"Forbidden\"}";

    /** Default bind address: loopback only. */
    public static final String DEFAULT_HOST = "127.0.0.1";

    private static final Set<String> LOOPBACK_NAMES = Set.of("localhost", "127.0.0.1", "[::1]");

    private final String host;
    private final int port;
    private final SynthesisMCPServer delegate;
    private final Logger log;
    private final ObjectMapper mapper;

    private HttpServer server;
    private final List<HttpServer> extraServers = new ArrayList<>();
    private boolean loopbackBound;

    /**
     * Binds to the loopback address ({@value #DEFAULT_HOST}).
     *
     * @param port     TCP port to listen on
     * @param delegate the MCP server instance whose {@code handleMessage} will be called
     * @param log      logger shared with the parent server
     */
    public McpHttpServer(int port, SynthesisMCPServer delegate, Logger log) {
        this(DEFAULT_HOST, port, delegate, log);
    }

    /**
     * @param host     address to bind to; anything but a loopback address exposes the
     *                 unauthenticated tools to the network
     * @param port     TCP port to listen on (0 picks a free port, see {@link #getPort()})
     * @param delegate the MCP server instance whose {@code handleMessage} will be called
     * @param log      logger shared with the parent server
     */
    public McpHttpServer(String host, int port, SynthesisMCPServer delegate, Logger log) {
        this.host = host;
        this.port = port;
        this.delegate = delegate;
        this.log = log;
        this.mapper = new ObjectMapper();
    }

    /**
     * Starts the HTTP server.  Returns immediately; the server runs on daemon threads.
     *
     * @throws IOException if the port is already in use or cannot be bound
     */
    public void start() throws IOException {
        InetAddress address = InetAddress.getByName(host);
        loopbackBound = address.isLoopbackAddress();
        server = createServer(address, port);
        log.info("MCP HTTP server listening on http://" + format(address) + ":" + getPort() + "/mcp");
        if (DEFAULT_HOST.equals(host)) {
            // Best effort: also listen on IPv6 loopback, same port, for clients that try ::1 first.
            try {
                extraServers.add(createServer(InetAddress.getByName("::1"), getPort()));
                log.info("MCP HTTP server also listening on http://[::1]:" + getPort() + "/mcp");
            } catch (IOException e) {
                log.fine("IPv6 loopback not available: " + e.getMessage());
            }
        }
        if (!loopbackBound) {
            log.warning("MCP HTTP server is bound to " + format(address)
                    + ", not loopback: its tools have no authentication and are reachable from the network");
        }
    }

    private HttpServer createServer(InetAddress address, int bindPort) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress(address, bindPort), 0);
        s.createContext("/mcp", this::handleMcp);
        s.createContext("/health", this::handleHealth);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.start();
        return s;
    }

    private static String format(InetAddress address) {
        return address instanceof Inet6Address ? "[" + address.getHostAddress() + "]" : address.getHostAddress();
    }

    /** The port actually bound (useful when constructed with port 0). */
    public int getPort() {
        return server != null ? server.getAddress().getPort() : port;
    }

    /** Stops the server immediately. */
    public void stop() {
        if (server != null) {
            server.stop(0);
        }
        extraServers.forEach(s -> s.stop(0));
        extraServers.clear();
    }

    /**
     * Refuses a request (403) whose Origin is not a loopback origin, or, while bound to
     * loopback, whose Host is not a loopback name. Returns true when the request was refused.
     */
    private boolean refuseUntrusted(HttpExchange exchange) throws IOException {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !isLoopbackOrigin(origin)) {
            log.warning("HTTP MCP refused a request from origin " + origin);
            respond(exchange, 403, FORBIDDEN_RESPONSE);
            return true;
        }
        if (loopbackBound) {
            String hostHeader = exchange.getRequestHeaders().getFirst("Host");
            if (hostHeader == null || !isLoopbackName(stripPort(hostHeader))) {
                log.warning("HTTP MCP refused a request for host " + hostHeader);
                respond(exchange, 403, FORBIDDEN_RESPONSE);
                return true;
            }
        }
        if (origin != null) {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
            exchange.getResponseHeaders().set("Vary", "Origin");
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "POST, GET, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        }
        return false;
    }

    static boolean isLoopbackOrigin(String origin) {
        try {
            URI uri = URI.create(origin.trim());
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            return uri.getHost() != null && isLoopbackName(uri.getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static boolean isLoopbackName(String name) {
        return LOOPBACK_NAMES.contains(name.toLowerCase(Locale.ROOT));
    }

    /** "localhost:8775" -> "localhost", "[::1]:8775" -> "[::1]", "[::1]" -> "[::1]". */
    static String stripPort(String hostHeader) {
        String h = hostHeader.trim();
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end > 0 ? h.substring(0, end + 1) : h;
        }
        int colon = h.indexOf(':');
        return colon >= 0 ? h.substring(0, colon) : h;
    }

    // -----------------------------------------------------------------------
    // Request handlers
    // -----------------------------------------------------------------------

    private void handleMcp(HttpExchange exchange) throws IOException {
        if (refuseUntrusted(exchange)) {
            return;
        }

        if ("OPTIONS".equals(exchange.getRequestMethod())) {
            respond(exchange, 204, "");
            return;
        }

        if (!"POST".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, "{\"error\":\"Method Not Allowed — use POST\"}");
            return;
        }

        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode request = mapper.readTree(body);
            log.fine("HTTP MCP request: " + body);

            Object result = delegate.handleMessage(request);

            String json = result != null ? mapper.writeValueAsString(result) : "{}";
            log.fine("HTTP MCP response: " + json);

            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().close();

        } catch (Exception e) {
            log.warning("HTTP MCP error: " + e.getMessage());
            String errBody = "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":"
                    + "\"Internal error: " + escapeJsonString(e.getMessage()) + "\"}}";
            respond(exchange, 500, errBody);
        }
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (refuseUntrusted(exchange)) {
            return;
        }
        respond(exchange, 200, HEALTH_RESPONSE);
    }

    // -----------------------------------------------------------------------
    // Utilities
    // -----------------------------------------------------------------------

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.getResponseBody().close();
    }

    private String escapeJsonString(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
