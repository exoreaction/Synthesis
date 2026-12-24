package io.exoreaction.synthesis.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.exoreaction.synthesis.analyzer.AnalysisResult;
import io.exoreaction.synthesis.core.FileMetadata;
import io.exoreaction.synthesis.core.WorkspaceManager;
import io.exoreaction.synthesis.index.FileIndexer;
import io.exoreaction.synthesis.index.SearchIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** The context handleAsk sends: the "model" is cat, so the answer is the prompt itself. */
@DisabledOnOs(OS.WINDOWS)
class McpAskContextTest {

    @TempDir
    Path tempDir;

    private String promptWith(String aiOption) throws Exception {
        return ask("[\"cat\"]", aiOption, false).get("answer").asText();
    }

    private com.fasterxml.jackson.databind.JsonNode ask(String command, String aiOption, boolean ground)
            throws Exception {
        WorkspaceManager workspace = new WorkspaceManager(tempDir);
        workspace.init("test", "general");
        Files.writeString(tempDir.resolve(".synthesis/config.yaml"),
                "ai:\n  enabled: true\n  provider: cli\n  command: " + command + "\n" + aiOption);
        Path file = tempDir.resolve("long.md");
        Files.writeString(file, "findme\n" + "x".repeat(6000) + "\nTAIL-MARKER\n");
        try (SearchIndex index = new SearchIndex(workspace.getIndexPath())) {
            FileMetadata meta = FileMetadata.of(file, tempDir, Files.size(file),
                    Files.getLastModifiedTime(file).toInstant(), null);
            index.addDocument(new FileIndexer().createDocument(meta, AnalysisResult.minimal("long", "findme")));
            index.commit();
        }
        ObjectMapper mapper = new ObjectMapper();
        return new SynthesisToolHandler(mapper, tempDir)
                .handleAsk(mapper.createObjectNode().put("query", "findme").put("ground", ground));
    }

    @Test
    void cutFileIsMarkedAtTheDefaultLimit() throws Exception {
        String prompt = promptWith("");
        assertFalse(prompt.contains("TAIL-MARKER"));
        assertTrue(prompt.contains("[TRUNCATED: first 4096 of 6020 bytes shown"), prompt);
    }

    /** Stored pins are re-checked over the first PIN_PREVIEW_BYTES, so the prompt limit must not move them. */
    @Test
    void groundingPinsIgnoreContextBytesPerFile() throws Exception {
        Path script = tempDir.resolve("model.sh");
        Files.writeString(script, """
                case "$(cat)" in
                  *"grounding verifier"*) echo '[{"claim":"One claim.","supportedBy":"long.md","note":null}]' ;;
                  *) echo "One claim." ;;
                esac
                """);
        var grounding = ask("[\"sh\", \"" + script + "\"]", "  contextBytesPerFile: 8192\n", true).get("grounding");

        String window = io.exoreaction.synthesis.util.FileUtils.readPreview(tempDir.resolve("long.md"), 4096);
        assertEquals(io.exoreaction.synthesis.ai.Grounder.FileUnit.of("long.md", window).sha256(),
                grounding.at("/grounded/0/sha256").asText(), grounding.toString());
    }

    /** The same option through the command line. */
    @Test
    void cliAskHonoursContextBytesPerFile() throws Exception {
        promptWith("  contextBytesPerFile: 8192\n");
        var out = new java.io.ByteArrayOutputStream();
        java.io.PrintStream original = System.out;
        System.setOut(new java.io.PrintStream(out));
        try {
            assertEquals(0, new picocli.CommandLine(new io.exoreaction.synthesis.SynthesisApp())
                    .execute("-d", tempDir.toString(), "ask", "findme"));
        } finally {
            System.setOut(original);
        }
        assertTrue(out.toString().contains("TAIL-MARKER"), out.toString());
    }

    @Test
    void contextBytesPerFileIsHonoured() throws Exception {
        String prompt = promptWith("  contextBytesPerFile: 8192\n");
        assertTrue(prompt.contains("TAIL-MARKER"));
        assertFalse(prompt.contains("[TRUNCATED: first"));
    }
}
