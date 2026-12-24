package io.exoreaction.synthesis.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.exoreaction.synthesis.index.SearchResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** Front matter in search metadata, and sort=date_asc|date_desc. */
class FrontMatterSortTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = new ObjectMapper();

    private Path issue(String name, String created) throws Exception {
        Path p = tempDir.resolve(name);
        Files.writeString(p, String.join("\n",
                "---",
                "type: \"issue\"",
                "title: \"#42 slice: parser: resolve units\"",
                "state: open",
                "created: \"" + created + "\"",
                "labels: []",
                "tags:",
                "  - parser",
                "---",
                "# Body",
                "created: 1999-01-01 is body text, not front matter",
                ""));
        return p;
    }

    @Test
    void read_keepsTopLevelScalarsOnly() throws Exception {
        Map<String, String> fm = FrontMatterReader.read(issue("a.md", "2026-11-17"), "MARKDOWN");
        assertEquals("issue", fm.get("type"));
        assertEquals("#42 slice: parser: resolve units", fm.get("title"));
        assertEquals("open", fm.get("state"));
        assertEquals("2026-11-17", fm.get("created"));
        assertFalse(fm.containsKey("labels"), "inline list skipped");
        assertFalse(fm.containsKey("tags"), "block list skipped");
        assertEquals(Optional.of("2026-11-17"), FrontMatterReader.date(fm));
    }

    @Test
    void read_ignoresNonMarkdownMissingAndUnterminatedFrontMatter() throws Exception {
        Path p = issue("b.md", "2026-01-01");
        assertTrue(FrontMatterReader.read(p, "CODE").isEmpty());
        assertTrue(FrontMatterReader.read(tempDir.resolve("missing.md"), "MARKDOWN").isEmpty());
        Path plain = tempDir.resolve("plain.md");
        Files.writeString(plain, "# Title\ncreated: 2026-01-01\n");
        assertTrue(FrontMatterReader.read(plain, "MARKDOWN").isEmpty());
        Path open = tempDir.resolve("open.md");
        Files.writeString(open, "---\ncreated: 2026-01-01\n" + "x: y\n".repeat(FrontMatterReader.MAX_LINES + 5));
        assertTrue(FrontMatterReader.read(open, "MARKDOWN").isEmpty());
    }

    @Test
    void date_usesFirstPresentKeyAndIsoPrefix() {
        assertEquals(Optional.of("2026-03-04"),
                FrontMatterReader.date(Map.of("updated", "2026-09-09", "date", "2026-03-04T10:00:00Z")));
        assertEquals(Optional.empty(), FrontMatterReader.date(Map.of("created", "last week")));
    }

    @Test
    void sortByDate_ordersDatedHitsAndKeepsUndatedLastInRelevanceOrder() throws Exception {
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, tempDir);
        Path late = issue("late.md", "2026-11-17");
        Path early = issue("early.md", "2026-06-05");
        Path code = tempDir.resolve("x.ts");
        Files.writeString(code, "const x = 1;\n");

        ArrayNode results = mapper.createArrayNode();
        for (Path p : List.of(late, code, early)) {
            String type = p.toString().endsWith(".md") ? "MARKDOWN" : "CODE";
            SearchResult r = new SearchResult(p, p.getFileName().toString(), 1f, p.getFileName().toString(),
                    type, null, "summary", "", "", Files.size(p));
            results.add(handler.buildSearchResultNode(r, "x", 300, 0));
        }
        assertEquals("2026-11-17", results.get(0).path("metadata").path("date").asText());

        ObjectNode asc = mapper.createObjectNode();
        asc.set("results", results.deepCopy());
        List<String> ascOrder = names(handler.sortByDate(asc, "date_asc"));
        assertEquals(List.of("early.md", "late.md", "x.ts"), ascOrder);

        ObjectNode desc = mapper.createObjectNode();
        desc.set("results", results.deepCopy());
        assertEquals(List.of("late.md", "early.md", "x.ts"), names(handler.sortByDate(desc, "date_desc")));

        ObjectNode rel = mapper.createObjectNode();
        rel.set("results", results.deepCopy());
        assertEquals(List.of("late.md", "x.ts", "early.md"), names(handler.sortByDate(rel, "relevance")));
    }

    @Test
    void blockScalarMarkers_areNotValues() throws Exception {
        Path p = tempDir.resolve("block.md");
        Files.writeString(p, "---\ntitle: >-\n  folded\nbody: |2-\n  text\nstate: open\n---\n");
        assertEquals(java.util.Map.of("state", "open"), FrontMatterReader.read(p, "MARKDOWN"));
    }

    @Test
    void quotedValuesAndIndentedDashes_areReadAsWritten() throws Exception {
        Path p = tempDir.resolve("quoted.md");
        Files.writeString(p, "---\ntitle: \"[WIP] Fix parser\"\nbody: |\n  ---\n  text\ncreated: \"2026-11-17\" # imported\n---\n");
        assertEquals(java.util.Map.of("title", "[WIP] Fix parser", "created", "2026-11-17"),
                FrontMatterReader.read(p, "MARKDOWN"));
    }

    @Test
    void commentsAreNotPartOfPlainValues() throws Exception {
        Path p = tempDir.resolve("comments.md");
        Files.writeString(p, "---\nstate: open # triage\nissue: a#42\ntitle: >- # folded\n  text\nnone: # nothing\n---\n");
        assertEquals(Map.of("state", "open", "issue", "a#42"), FrontMatterReader.read(p, "MARKDOWN"));
    }

    @Test
    void handleSearch_appliesTheSort() throws Exception {
        var workspace = new io.exoreaction.synthesis.core.WorkspaceManager(tempDir);
        workspace.init("test", "general");
        try (var index = new io.exoreaction.synthesis.index.SearchIndex(workspace.getIndexPath())) {
            for (Path p : List.of(issue("a.md", "2026-09-01"), issue("b.md", "2026-06-05"), issue("c.md", "2026-11-17"))) {
                var meta = io.exoreaction.synthesis.core.FileMetadata.of(p, tempDir, Files.size(p),
                        Files.getLastModifiedTime(p).toInstant(), null);
                index.addDocument(new io.exoreaction.synthesis.index.FileIndexer()
                        .createDocument(meta, io.exoreaction.synthesis.analyzer.AnalysisResult.minimal("issue", Files.readString(p))));
            }
            index.commit();
        }
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, tempDir);
        for (var expected : java.util.Map.of("date_asc", List.of("b.md", "a.md", "c.md"),
                "date_desc", List.of("c.md", "a.md", "b.md")).entrySet()) {
            ObjectNode params = mapper.createObjectNode();
            params.put("query", "slice");
            params.put("sort", expected.getKey());
            JsonNode response = handler.handleSearch(params);
            assertEquals(expected.getValue(), names(response), expected.getKey());
            JsonNode metadata = response.get("results").get(0).get("metadata");
            assertTrue(metadata.has("date"), "the date is always returned");
            assertFalse(metadata.has("frontMatter"), "front matter only on request");
            params.put("frontMatter", true);
            assertEquals("open", handler.handleSearch(params).get("results").get(0)
                    .at("/metadata/frontMatter/state").asText());
        }
    }

    @Test
    void invalidSort_isRejected() {
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, tempDir);
        ObjectNode params = mapper.createObjectNode();
        params.put("query", "x");
        params.put("sort", "newest");
        SynthesisToolHandler.McpToolException e = assertThrows(SynthesisToolHandler.McpToolException.class,
                () -> handler.handleSearch(params));
        assertTrue(e.getMessage().contains("sort must be one of"), e.getMessage());
    }

    private List<String> names(JsonNode response) {
        return java.util.stream.StreamSupport.stream(response.get("results").spliterator(), false)
                .map(r -> r.get("fileName").asText()).toList();
    }
}
