package io.exoreaction.synthesis.graph.lang;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #507: extension matching across the language seam ignores case, in every place that asks,
 * so a {@code Foo.JAVA} is either a Java file everywhere or nowhere -- never gated in by one
 * site and dropped by the next.
 */
class ExtTest {

    @TempDir
    Path tempDir;

    @Test
    void matches_ignores_case_and_requires_the_whole_suffix() {
        Ext java = new Ext(".java");
        assertTrue(java.matches("Foo.java"));
        assertTrue(java.matches("Foo.JAVA"));
        assertTrue(java.matches("src/main/java/Foo.Java"));
        assertFalse(java.matches("Foo.jav"));
        assertFalse(java.matches("Foo.javax"));
        assertFalse(java.matches("java"));
        assertFalse(java.matches(""));
    }

    @Test
    void stripFrom_removes_the_suffix_whatever_its_case() {
        Ext kt = new Ext(".kt");
        assertEquals("StringExt", kt.stripFrom("StringExt.kt"));
        assertEquals("StringExt", kt.stripFrom("StringExt.KT"));
        assertEquals("README.md", kt.stripFrom("README.md"));
    }

    @Test
    void java_findFiles_and_class_name_accept_upper_case_extension() throws IOException {
        Path src = Files.createDirectories(tempDir.resolve("p/src/main/java/com"));
        Files.writeString(src.resolve("Foo.JAVA"), "package com; class Foo {}");
        Files.writeString(src.resolve("Bar.java"), "package com; class Bar {}");

        JavaLanguageExtractor x = new JavaLanguageExtractor();
        List<Path> found = x.findFiles(tempDir.resolve("p"), new ExclusionRules(false));
        assertEquals(2, found.size());
        assertEquals("Foo", x.extractClassName(src.resolve("Foo.JAVA")));
    }

    @Test
    void kotlin_findFiles_and_file_class_name_accept_upper_case_extension() throws IOException {
        Path src = Files.createDirectories(tempDir.resolve("p/src/main/kotlin"));
        Files.writeString(src.resolve("Util.KT"), "fun x() = 1");

        KotlinLanguageExtractor x = new KotlinLanguageExtractor();
        assertEquals(1, x.findFiles(tempDir.resolve("p"), new ExclusionRules(false)).size());
        assertEquals("Util", x.extractKotlinFileClassName(src.resolve("Util.KT")));
    }

    @Test
    void typescript_findFiles_accepts_upper_case_and_still_excludes_declarations() throws IOException {
        Path src = Files.createDirectories(tempDir.resolve("p/src"));
        Files.writeString(src.resolve("a.TS"), "export const a = 1;");
        Files.writeString(src.resolve("b.Tsx"), "export const b = 1;");
        Files.writeString(src.resolve("types.D.TS"), "export type T = string;");
        Files.writeString(src.resolve("types.d.ts"), "export type U = string;");

        List<Path> found = new TypeScriptLanguageExtractor().findFiles(tempDir.resolve("p"), new ExclusionRules(false));
        assertEquals(List.of("a.TS", "b.Tsx"),
                found.stream().map(p -> p.getFileName().toString()).sorted().toList());
    }
}
