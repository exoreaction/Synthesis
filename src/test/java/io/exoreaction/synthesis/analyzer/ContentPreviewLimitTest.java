package io.exoreaction.synthesis.analyzer;

import io.exoreaction.synthesis.config.ConfigLoader;
import io.exoreaction.synthesis.config.SynthesisConfig;
import io.exoreaction.synthesis.core.FileMetadata;
import io.exoreaction.synthesis.util.FileUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** {@code search.contentPreviewBytes} sets how much of each text file the full-text index sees. */
class ContentPreviewLimitTest {

    private static final String MARKER = "lateMarkerTerm";

    @TempDir
    Path tempDir;

    /** A file whose marker sits after the first 20 KB. */
    private FileMetadata fileWithLateMarker(String name, FileUtils.FileType type, String language,
                                            String filler) throws Exception {
        Path p = tempDir.resolve(name);
        String body = (filler + "\n").repeat(20_000 / (filler.length() + 1) + 1) + MARKER + "\n";
        Files.writeString(p, body);
        return new FileMetadata(p, name, name, name.substring(name.lastIndexOf('.')), type, language,
                Files.size(p), Instant.now(), null);
    }

    @Test
    void defaultRegistry_keepsTenKilobytes() throws Exception {
        FileMetadata ts = fileWithLateMarker("big.ts", FileUtils.FileType.CODE, "TypeScript", "const a = 1;");
        String preview = new AnalyzerRegistry().analyze(ts).contentPreview();
        assertEquals(AnalyzerRegistry.DEFAULT_CONTENT_PREVIEW_BYTES, preview.length());
        assertFalse(preview.contains(MARKER));
    }

    @Test
    void largerLimit_makesLateContentSearchable_forCodeMarkdownYamlAndText() throws Exception {
        AnalyzerRegistry registry = new AnalyzerRegistry(64 * 1024);
        assertTrue(registry.analyze(fileWithLateMarker("big.ts", FileUtils.FileType.CODE, "TypeScript",
                "const a = 1;")).contentPreview().contains(MARKER), "code");
        assertTrue(registry.analyze(fileWithLateMarker("big.md", FileUtils.FileType.MARKDOWN, null,
                "Some prose line.")).contentPreview().contains(MARKER), "markdown");
        assertTrue(registry.analyze(fileWithLateMarker("big.yaml", FileUtils.FileType.YAML, null,
                "# comment line")).contentPreview().contains(MARKER), "yaml");
        assertTrue(registry.analyze(fileWithLateMarker("big.txt", FileUtils.FileType.OTHER, null,
                "plain text line")).contentPreview().contains(MARKER), "generic");
    }

    @Test
    void nonPositiveLimit_fallsBackToDefault() throws Exception {
        FileMetadata ts = fileWithLateMarker("big.ts", FileUtils.FileType.CODE, "TypeScript", "const a = 1;");
        assertEquals(AnalyzerRegistry.DEFAULT_CONTENT_PREVIEW_BYTES,
                new AnalyzerRegistry(0).analyze(ts).contentPreview().length());
    }

    @Test
    void forConfig_readsSearchContentPreviewBytesFromConfigYaml() throws Exception {
        Path ws = Files.createDirectories(tempDir.resolve("ws"));
        Files.createDirectories(ws.resolve(".synthesis"));
        Files.writeString(ws.resolve(".synthesis/config.yaml"), "search:\n  contentPreviewBytes: 65536\n");
        SynthesisConfig config = ConfigLoader.load(ws);
        assertEquals(65536, config.getSearch().getContentPreviewBytes());

        FileMetadata ts = fileWithLateMarker("big.ts", FileUtils.FileType.CODE, "TypeScript", "const a = 1;");
        assertTrue(AnalyzerRegistry.forConfig(config).analyze(ts).contentPreview().contains(MARKER));
        assertEquals(10240, new SynthesisConfig().getSearch().getContentPreviewBytes());
    }
}
