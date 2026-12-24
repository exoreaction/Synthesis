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
        WorkspaceManager workspace = new WorkspaceManager(tempDir);
        workspace.init("test", "general");
        Files.writeString(tempDir.resolve(".synthesis/config.yaml"),
                "ai:\n  enabled: true\n  provider: cli\n  command: [\"cat\"]\n" + aiOption);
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
                .handleAsk(mapper.createObjectNode().put("query", "findme")).get("answer").asText();
    }

    @Test
    void cutFileIsMarkedAtTheDefaultLimit() throws Exception {
        String prompt = promptWith("");
        assertFalse(prompt.contains("TAIL-MARKER"));
        assertTrue(prompt.contains("[TRUNCATED: first 4096 of 6020 bytes shown"), prompt);
    }

    @Test
    void contextBytesPerFileIsHonoured() throws Exception {
        String prompt = promptWith("  contextBytesPerFile: 8192\n");
        assertTrue(prompt.contains("TAIL-MARKER"));
        assertFalse(prompt.contains("[TRUNCATED: first"));
    }
}
