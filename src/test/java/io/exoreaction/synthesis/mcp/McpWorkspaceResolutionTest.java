package io.exoreaction.synthesis.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The MCP {@code workspace} parameter resolves workspace names in single- and
 * multi-workspace mode, and fails with the list of known workspaces otherwise.
 */
class McpWorkspaceResolutionTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    private ObjectNode params(String workspace) {
        ObjectNode p = mapper.createObjectNode();
        if (workspace != null) {
            p.put("workspace", workspace);
        }
        return p;
    }

    @Test
    void noWorkspaceParam_returnsDefault() throws Exception {
        Path alpha = Files.createDirectory(tempDir.resolve("alpha"));
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, alpha, List.of(alpha));
        assertEquals(alpha, handler.resolveWorkspace(params(null)));
        assertEquals(alpha, handler.resolveWorkspace(params("  ")));
    }

    @Test
    void singleWorkspaceMode_basenameResolvesToTheConfiguredWorkspace() throws Exception {
        Path alpha = Files.createDirectory(tempDir.resolve("alpha.ai"));
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, alpha, List.of(alpha));
        assertEquals(alpha, handler.resolveWorkspace(params("alpha.ai")));
    }

    @Test
    void multiWorkspaceMode_basenameResolvesToTheMatchingWorkspace() throws Exception {
        Path alpha = Files.createDirectory(tempDir.resolve("alpha"));
        Path beta = Files.createDirectory(tempDir.resolve("beta-history"));
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, alpha, List.of(alpha, beta));
        assertEquals(beta, handler.resolveWorkspace(params("beta-history")));
    }

    @Test
    void absolutePath_isUsedAsGiven() throws Exception {
        Path alpha = Files.createDirectory(tempDir.resolve("alpha"));
        Path other = Files.createDirectory(tempDir.resolve("other"));
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, alpha, List.of(alpha));
        assertEquals(other, handler.resolveWorkspace(params(other.toString())));
    }

    @Test
    void unknownName_failsAndListsKnownWorkspaces() throws Exception {
        Path alpha = Files.createDirectory(tempDir.resolve("alpha"));
        Path beta = Files.createDirectory(tempDir.resolve("beta"));
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, alpha, List.of(alpha, beta));
        SynthesisToolHandler.McpToolException e = assertThrows(SynthesisToolHandler.McpToolException.class,
                () -> handler.resolveWorkspace(params("no-such-workspace-xyz")));
        assertTrue(e.getMessage().contains("Unknown workspace 'no-such-workspace-xyz'"), e.getMessage());
        assertTrue(e.getMessage().contains("alpha"), e.getMessage());
        assertTrue(e.getMessage().contains("beta"), e.getMessage());
    }

    @Test
    void sameBasenameTwice_isAmbiguous() throws Exception {
        Path one = Files.createDirectories(tempDir.resolve("a/repo"));
        Path two = Files.createDirectories(tempDir.resolve("b/repo"));
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, one, List.of(one, two));
        SynthesisToolHandler.McpToolException e = assertThrows(SynthesisToolHandler.McpToolException.class,
                () -> handler.resolveWorkspace(params("repo")));
        assertTrue(e.getMessage().startsWith("Ambiguous workspace 'repo'"), e.getMessage());
    }
}
