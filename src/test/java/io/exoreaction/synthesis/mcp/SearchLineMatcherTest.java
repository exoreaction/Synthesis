package io.exoreaction.synthesis.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.exoreaction.synthesis.index.SearchResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Line-level matches with line numbers for MCP search hits. */
class SearchLineMatcherTest {

    @TempDir
    Path tempDir;

    private static final String SOURCE = String.join("\n",
            "import { x } from './x';",                                   // 1
            "",                                                           // 2
            "export function parseDuration(s: string, rate = 120) {",     // 3
            "  // units -> ms",                                           // 4
            "  return Math.round(units * (60000 / rate));",              // 5
            "}",                                                          // 6
            "const parseDurationAlias = parseDuration;",                 // 7
            "");

    private Path write(String name, String content) throws Exception {
        Path p = tempDir.resolve(name);
        Files.writeString(p, content);
        return p;
    }

    @Test
    void terms_stripsLuceneSyntaxAndExclusions() {
        assertEquals(List.of("parseduration", "rate"), SearchLineMatcher.terms("content:parseDuration AND rate*"));
        assertEquals(List.of("time-grid"), SearchLineMatcher.terms("\"time-grid\" -scalar NOT drift"));
        assertEquals(List.of("units", "ms"), SearchLineMatcher.terms("units~2 OR +ms^3"));
        assertEquals(List.of(), SearchLineMatcher.terms("a OR b"));
    }

    @Test
    void find_returnsOneBasedLineNumbersInFileOrder() throws Exception {
        Path f = write("dur.ts", SOURCE);
        List<SearchLineMatcher.LineMatch> m = SearchLineMatcher.find(f, "CODE", "parseDuration", 5);
        assertEquals(List.of(3, 7), m.stream().map(SearchLineMatcher.LineMatch::line).toList());
        assertEquals("export function parseDuration(s: string, rate = 120) {", m.get(0).text());
    }

    @Test
    void find_prefersLinesWithMoreDistinctTerms() throws Exception {
        Path f = write("dur.ts", SOURCE);
        // line 3 has "rate" only; line 5 has "round" and "rate" → max 1 keeps line 5, not the first hit
        List<SearchLineMatcher.LineMatch> m = SearchLineMatcher.find(f, "CODE", "round rate", 1);
        assertEquals(List.of(5), m.stream().map(SearchLineMatcher.LineMatch::line).toList());
        // ties go to the earlier line, and the output is in file order
        m = SearchLineMatcher.find(f, "CODE", "parseDuration rate", 2);
        assertEquals(List.of(3, 5), m.stream().map(SearchLineMatcher.LineMatch::line).toList());
    }

    @Test
    void find_skipsNonTextTypesOversizedFilesAndDisabledMax() throws Exception {
        Path f = write("dur.ts", SOURCE);
        assertTrue(SearchLineMatcher.find(f, "PDF", "parseDuration", 3).isEmpty());
        assertTrue(SearchLineMatcher.find(f, "CODE", "parseDuration", 0).isEmpty());
        assertTrue(SearchLineMatcher.find(tempDir.resolve("missing.ts"), "CODE", "parseDuration", 3).isEmpty());
        Path big = write("big.ts", "parseDuration\n" + "x".repeat((int) SearchLineMatcher.MAX_FILE_BYTES));
        assertTrue(SearchLineMatcher.find(big, "CODE", "parseDuration", 3).isEmpty());
    }

    @Test
    void clip_keepsTheMatchInsideALongLine() {
        String line = "    " + "a".repeat(500) + " needle " + "b".repeat(500);
        String clipped = SearchLineMatcher.clip(line, List.of("needle"));
        assertTrue(clipped.contains("needle"), clipped);
        assertTrue(clipped.startsWith("…") && clipped.endsWith("…"), clipped);
        assertTrue(clipped.length() <= SearchLineMatcher.MAX_LINE_CHARS + 2);
    }

    @Test
    void searchResultNode_carriesMatchesForCodeHits() throws Exception {
        Path f = write("dur.ts", SOURCE);
        ObjectMapper mapper = new ObjectMapper();
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, tempDir);
        SearchResult hit = new SearchResult(f, "dur.ts", 1.0f, "dur.ts", "CODE", "TypeScript",
                "TypeScript source, 7 lines of code", "parseDuration", "", Files.size(f));

        ObjectNode node = handler.buildSearchResultNode(hit, "parseDuration", 300, 3);
        JsonNode matches = node.get("matches");
        assertNotNull(matches, node.toPrettyString());
        assertEquals(3, matches.get(0).get("line").asInt());
        assertTrue(matches.get(0).get("text").asText().contains("parseDuration"));

        assertFalse(handler.buildSearchResultNode(hit, "parseDuration", 300, 0).has("matches"));
    }

    @Test
    void searchResponse_readsOnlyTheTopHits() throws Exception {
        Path f = write("dur.ts", SOURCE);
        ObjectMapper mapper = new ObjectMapper();
        SynthesisToolHandler handler = new SynthesisToolHandler(mapper, tempDir);
        SearchResult hit = new SearchResult(f, "dur.ts", 1.0f, "dur.ts", "CODE", "TypeScript",
                "TypeScript source, 7 lines of code", "parseDuration", "", Files.size(f));
        int n = SearchLineMatcher.MAX_MATCHED_RESULTS + 5;
        ObjectNode response = handler.buildSearchResponse(java.util.Collections.nCopies(n, hit), 1,
                tempDir.toString(), "parseDuration", 300, 3);
        JsonNode results = response.get("results");
        assertEquals(n, results.size());
        assertTrue(results.get(SearchLineMatcher.MAX_MATCHED_RESULTS - 1).has("matches"));
        assertFalse(results.get(SearchLineMatcher.MAX_MATCHED_RESULTS).has("matches"));
    }
}
