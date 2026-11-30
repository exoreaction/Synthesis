package io.exoreaction.synthesis.graph.lang;

/**
 * A source-file extension a {@link LanguageExtractor} claims (e.g. {@code ".java"},
 * {@code ".kt"}, {@code ".ts"}).
 *
 * <p>The record owns the matching rule (#507): every place that asks "does this file have
 * this extension" calls {@link #matches(String)} rather than its own {@code endsWith}, so
 * the registry gate, the extractor dispatch and each extractor's {@code findFiles} agree.
 * Matching ignores case, so {@code Foo.JAVA} is a Java file everywhere, as it already is
 * for {@code CrossFormatLinker.isReadableTextFile}.
 */
public record Ext(String suffix) {

    /** True when {@code fileNameOrPath} ends with this extension, ignoring case. */
    public boolean matches(String fileNameOrPath) {
        int n = suffix.length();
        return fileNameOrPath.length() >= n
                && fileNameOrPath.regionMatches(true, fileNameOrPath.length() - n, suffix, 0, n);
    }

    /** {@code fileName} without this extension when it {@link #matches} it; otherwise unchanged. */
    public String stripFrom(String fileName) {
        return matches(fileName) ? fileName.substring(0, fileName.length() - suffix.length()) : fileName;
    }
}
