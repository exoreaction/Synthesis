package io.exoreaction.synthesis.analyzer;

import io.exoreaction.synthesis.core.FileMetadata;

import java.io.IOException;
import java.util.List;

/**
 * Registry of file analyzers. Dispatches analysis requests to the
 * first matching specialized analyzer, falling back to {@link GenericAnalyzer}.
 *
 * <p>Analyzers are checked in priority order. The first analyzer that
 * returns {@code true} from {@link FileAnalyzer#canAnalyze} handles the file.
 */
public class AnalyzerRegistry {

    private final List<FileAnalyzer> analyzers;
    private final GenericAnalyzer fallback;

    /** Default characters of content kept per file for the full-text index (10 KB). */
    public static final int DEFAULT_CONTENT_PREVIEW_BYTES = 10240;

    public AnalyzerRegistry() {
        this(DEFAULT_CONTENT_PREVIEW_BYTES);
    }

    /**
     * @param contentPreviewBytes characters of content kept per text file (code, markdown,
     *                            yaml, other text); only this prefix is full-text searchable
     */
    public AnalyzerRegistry(int contentPreviewBytes) {
        int limit = contentPreviewBytes > 0 ? contentPreviewBytes : DEFAULT_CONTENT_PREVIEW_BYTES;
        this.fallback = new GenericAnalyzer(limit);
        this.analyzers = List.of(
                new MarkdownAnalyzer(limit),
                new CodeAnalyzer(limit),
                new YamlAnalyzer(limit),
                new PdfAnalyzer(),
                new ImageAnalyzer(),
                new VideoAnalyzer()
        );
    }

    /** A registry using the workspace's {@code search.contentPreviewBytes}. */
    public static AnalyzerRegistry forConfig(io.exoreaction.synthesis.config.SynthesisConfig config) {
        return config != null && config.getSearch() != null
                ? new AnalyzerRegistry(config.getSearch().getContentPreviewBytes())
                : new AnalyzerRegistry();
    }

    /**
     * Analyzes a file using the most appropriate analyzer.
     *
     * @param metadata file metadata from the scanner
     * @return analysis result (never null)
     */
    public AnalysisResult analyze(FileMetadata metadata) throws IOException {
        for (FileAnalyzer analyzer : analyzers) {
            if (analyzer.canAnalyze(metadata)) {
                return analyzer.analyze(metadata);
            }
        }
        return fallback.analyze(metadata);
    }
}
