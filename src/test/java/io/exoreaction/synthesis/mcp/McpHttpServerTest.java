package io.exoreaction.synthesis.mcp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The HTTP transport has no authentication, so it must bind to loopback by default and
 * refuse requests a web page could forge (foreign Origin) or reach via DNS rebinding
 * (non-loopback Host).
 */
class McpHttpServerTest {

    private static final String PING = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";

    @TempDir
    Path tempDir;

    private McpHttpServer http;

    @BeforeEach
    void start() throws IOException {
        SynthesisMCPServer delegate = new SynthesisMCPServer(tempDir);
        http = new McpHttpServer(0, delegate, Logger.getLogger("McpHttpServerTest"));
        http.start();
    }

    @AfterEach
    void stop() {
        http.stop();
    }

    @Test
    void defaultConstructorBindsToLoopbackOnly() throws IOException {
        // A connection to a non-loopback address of this machine must be refused.
        InetAddress lan = firstNonLoopbackAddress();
        assumeTrue(lan != null, "no non-loopback IPv4 interface on this machine");
        boolean connected;
        try (Socket s = new Socket(lan, http.getPort())) {
            connected = s.isConnected();
        } catch (IOException e) {
            connected = false;
        }
        assertFalse(connected, "the HTTP transport must not be reachable on " + lan.getHostAddress());
    }

    @Test
    void pingFromLocalClientWithoutOriginSucceeds() throws IOException {
        String response = post("localhost:" + http.getPort(), null, PING);
        assertEquals(200, status(response), response);
        assertTrue(response.contains("\"id\":1"), response);
        assertFalse(response.toLowerCase().contains("access-control-allow-origin"),
                "no CORS header without an Origin: " + response);
    }

    @Test
    void foreignOriginIsRefusedBeforeDispatch() throws IOException {
        String response = post("localhost:" + http.getPort(), "https://evil.example", PING);
        assertEquals(403, status(response), response);
        assertFalse(response.contains("\"id\":1"), "the request must not be dispatched: " + response);
    }

    @Test
    void foreignOriginPreflightIsRefused() throws IOException {
        String response = raw("OPTIONS /mcp HTTP/1.1\r\nHost: localhost:" + http.getPort()
                + "\r\nOrigin: https://evil.example\r\nConnection: close\r\n\r\n");
        assertEquals(403, status(response), response);
        assertFalse(response.contains("Access-Control-Allow-Origin: *"), response);
    }

    @Test
    void loopbackOriginIsAllowedAndEchoedNotWildcarded() throws IOException {
        String origin = "http://localhost:3000";
        String response = post("127.0.0.1:" + http.getPort(), origin, PING);
        assertEquals(200, status(response), response);
        assertTrue(response.toLowerCase().contains("access-control-allow-origin: " + origin), response);
        assertFalse(response.contains("Access-Control-Allow-Origin: *"), response);
    }

    @Test
    void rebindingHostHeaderIsRefused() throws IOException {
        String response = post("attacker.example:" + http.getPort(), null, PING);
        assertEquals(403, status(response), response);
    }

    @Test
    void healthEndpointIsGuardedToo() throws IOException {
        String ok = raw("GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
        assertEquals(200, status(ok), ok);
        String refused = raw("GET /health HTTP/1.1\r\nHost: localhost\r\nOrigin: https://evil.example\r\n"
                + "Connection: close\r\n\r\n");
        assertEquals(403, status(refused), refused);
    }

    @Test
    void requestWithoutHostHeaderIsRefused() throws IOException {
        // HTTP/1.0 allows a request without Host; while loopback-bound it must be refused.
        byte[] body = PING.getBytes(StandardCharsets.UTF_8);
        String response = raw("POST /mcp HTTP/1.0\r\nContent-Type: application/json\r\nContent-Length: "
                + body.length + "\r\n\r\n" + PING);
        assertEquals(403, status(response), response);
    }

    @Test
    void defaultConstructorAlsoListensOnIpv6Loopback() throws IOException {
        InetAddress v6 = InetAddress.getByName("::1");
        boolean ipv6Available;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0, 1, v6)) {
            ipv6Available = true;
        } catch (IOException e) {
            ipv6Available = false;
        }
        assumeTrue(ipv6Available, "IPv6 loopback not available");
        String response = rawTo(v6, "GET /health HTTP/1.1\r\nHost: [::1]:" + http.getPort()
                + "\r\nConnection: close\r\n\r\n");
        assertEquals(200, status(response), response);
    }

    @Test
    void explicitNonLoopbackHostBindsThereAndSkipsHostCheckButKeepsOriginCheck() throws IOException {
        InetAddress lan = firstNonLoopbackAddress();
        assumeTrue(lan != null, "no non-loopback IPv4 interface on this machine");
        McpHttpServer exposed = new McpHttpServer(lan.getHostAddress(), 0,
                new SynthesisMCPServer(tempDir), Logger.getLogger("McpHttpServerTest"));
        exposed.start();
        try {
            String hostOk = rawTo(lan, exposed.getPort(), "GET /health HTTP/1.1\r\nHost: some-name.example\r\n"
                    + "Connection: close\r\n\r\n");
            assertEquals(200, status(hostOk), hostOk);
            String foreign = rawTo(lan, exposed.getPort(), "GET /health HTTP/1.1\r\nHost: some-name.example\r\n"
                    + "Origin: https://evil.example\r\nConnection: close\r\n\r\n");
            assertEquals(403, status(foreign), foreign);
        } finally {
            exposed.stop();
        }
    }

    @Test
    void originAndHostParsing() {
        assertTrue(McpHttpServer.isLoopbackOrigin("http://localhost:8080"));
        assertTrue(McpHttpServer.isLoopbackOrigin("http://127.0.0.1"));
        assertTrue(McpHttpServer.isLoopbackOrigin("http://[::1]:9000"));
        assertFalse(McpHttpServer.isLoopbackOrigin("https://localhost.evil.example"));
        assertFalse(McpHttpServer.isLoopbackOrigin("null"));
        assertFalse(McpHttpServer.isLoopbackOrigin("file://localhost"));
        assertFalse(McpHttpServer.isLoopbackOrigin("http://localhost."));
        assertFalse(McpHttpServer.isLoopbackOrigin("http://127.0.0.2"));
        assertTrue(McpHttpServer.isLoopbackName("LOCALHOST"));
        assertFalse(McpHttpServer.isLoopbackName("0.0.0.0"));
        assertEquals("localhost", McpHttpServer.stripPort("localhost:8775"));
        assertEquals("[::1]", McpHttpServer.stripPort("[::1]:8775"));
        assertEquals("127.0.0.1", McpHttpServer.stripPort("127.0.0.1"));
    }

    // -------------------------------------------------------------------------

    private String post(String host, String origin, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder req = new StringBuilder()
                .append("POST /mcp HTTP/1.1\r\n")
                .append("Host: ").append(host).append("\r\n")
                .append("Content-Type: application/json\r\n")
                .append("Content-Length: ").append(bytes.length).append("\r\n");
        if (origin != null) {
            req.append("Origin: ").append(origin).append("\r\n");
        }
        req.append("Connection: close\r\n\r\n").append(body);
        return raw(req.toString());
    }

    private String raw(String request) throws IOException {
        return rawTo(InetAddress.getLoopbackAddress(), http.getPort(), request);
    }

    private String rawTo(InetAddress address, String request) throws IOException {
        return rawTo(address, http.getPort(), request);
    }

    private String rawTo(InetAddress address, int port, String request) throws IOException {
        try (Socket s = new Socket(address, port)) {
            s.setSoTimeout(10_000);
            OutputStream out = s.getOutputStream();
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            in.transferTo(buf);
            return buf.toString(StandardCharsets.UTF_8);
        }
    }

    private static int status(String response) {
        return Integer.parseInt(response.substring(9, 12));
    }

    private static InetAddress firstNonLoopbackAddress() throws IOException {
        var interfaces = java.net.NetworkInterface.getNetworkInterfaces();
        while (interfaces.hasMoreElements()) {
            var nic = interfaces.nextElement();
            if (!nic.isUp() || nic.isLoopback()) {
                continue;
            }
            var addresses = nic.getInetAddresses();
            while (addresses.hasMoreElements()) {
                InetAddress a = addresses.nextElement();
                if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                    return a;
                }
            }
        }
        return null;
    }
}
