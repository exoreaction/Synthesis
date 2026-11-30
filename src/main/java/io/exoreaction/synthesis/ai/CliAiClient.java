package io.exoreaction.synthesis.ai;

import io.exoreaction.synthesis.config.SynthesisConfig;
import io.exoreaction.synthesis.util.AnsiOutput;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * {@link AiClient} that delegates generation to a local CLI, e.g. Claude Code
 * ({@code claude -p}) or {@code pi -p}, so a CLI subscription is used instead of an API key.
 *
 * <p>The configured argv ({@code ai.command}) is executed with the prompt on stdin; stdout is
 * the answer. stdout and stderr are drained concurrently (same pattern as #325) and the process
 * tree is killed when {@code ai.timeoutSeconds} expires. {@code ANTHROPIC_API_KEY} is removed
 * from the child environment so {@code claude} bills the subscription rather than the API.
 * The child runs in {@code ai.workingDirectory}, defaulting to an empty directory under the
 * system temp dir so the CLI does not pick up the caller's project context (e.g. CLAUDE.md).
 *
 * <p>{@code maxTokens} and {@code temperature} cannot be enforced through a CLI and are ignored;
 * vision is not supported.
 */
public class CliAiClient implements AiClient {

    static final String STRIPPED_ENV_VAR = "ANTHROPIC_API_KEY";
    private static final int STDERR_TAIL_CHARS = 500;
    private static final ExecutorService IO = Executors.newVirtualThreadPerTaskExecutor();

    private final List<String> command;
    private final long timeoutSeconds;
    private final Path workingDirectory;

    CliAiClient(List<String> command, long timeoutSeconds) {
        this(command, timeoutSeconds, null);
    }

    CliAiClient(List<String> command, long timeoutSeconds, String workingDirectory) {
        this.command = List.copyOf(command);
        this.timeoutSeconds = timeoutSeconds;
        this.workingDirectory = workingDirectory == null || workingDirectory.isBlank()
                ? defaultWorkingDirectory()
                : Path.of(workingDirectory);
    }

    /** Neutral directory with no project context: {@code <java.io.tmpdir>/synthesis-ai-cli}. */
    static Path defaultWorkingDirectory() {
        return Path.of(System.getProperty("java.io.tmpdir"), "synthesis-ai-cli");
    }

    Path workingDirectory() {
        return workingDirectory;
    }

    /**
     * Creates a CliAiClient if AI is enabled and the configured command resolves.
     */
    public static Optional<AiClient> create(SynthesisConfig.AiConfig config) {
        if (!config.isEnabled()) {
            return Optional.empty();
        }
        Optional<AiClient> client = createIfAvailable(config);
        if (client.isEmpty()) {
            AnsiOutput.printWarning("AI provider 'cli' needs ai.command with an executable on PATH"
                    + " (configured: " + config.getCommand() + ").");
            System.out.println("  Example: command: [\"claude\", \"-p\", \"--model\", \"haiku\"]");
        }
        return client;
    }

    /**
     * Creates a CliAiClient when the configured command resolves, bypassing the enabled flag.
     */
    public static Optional<AiClient> createIfAvailable(SynthesisConfig.AiConfig config) {
        if (!isCommandAvailable(config.getCommand())) {
            return Optional.empty();
        }
        return Optional.of(new CliAiClient(config.getCommand(), config.getTimeoutSeconds(),
                config.getWorkingDirectory()));
    }

    /**
     * True when {@code command[0]} is an executable path or resolves on {@code PATH}.
     */
    public static boolean isCommandAvailable(List<String> command) {
        if (command == null || command.isEmpty() || command.get(0) == null || command.get(0).isBlank()) {
            return false;
        }
        return resolveExecutable(command.get(0), System.getenv("PATH")).isPresent();
    }

    static Optional<Path> resolveExecutable(String executable, String pathEnv) {
        if (executable.contains(File.separator)) {
            return Optional.of(Path.of(executable)).filter(CliAiClient::isExecutableFile);
        }
        return Optional.ofNullable(pathEnv).stream()
                .flatMap(p -> Arrays.stream(p.split(File.pathSeparator)))
                .filter(dir -> !dir.isBlank())
                .map(dir -> Path.of(dir, executable))
                .filter(CliAiClient::isExecutableFile)
                .findFirst();
    }

    private static boolean isExecutableFile(Path path) {
        return Files.isRegularFile(path) && Files.isExecutable(path);
    }

    @Override
    public String generate(String prompt, int maxTokens) {
        return run(prompt);
    }

    @Override
    public GenerationResult generateWithMeta(String prompt, int maxTokens, double temperature) {
        return new GenerationResult(run(prompt), false);
    }

    /**
     * Not supported: the CLI provider is text-only.
     *
     * @throws UnsupportedOperationException always
     */
    @Override
    public String generateFromImage(Path imagePath, String prompt, int maxTokens) {
        throw new UnsupportedOperationException("Vision is not supported by AI provider 'cli'");
    }

    @Override
    public boolean supportsVision() {
        return false;
    }

    /**
     * Returns the value after {@code --model} when present, otherwise the joined command.
     */
    @Override
    public String getModel() {
        int idx = command.indexOf("--model");
        return idx >= 0 && idx + 1 < command.size()
                ? command.get(idx + 1)
                : String.join(" ", command);
    }

    List<String> getCommand() {
        return command;
    }

    private String run(String prompt) {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.environment().remove(STRIPPED_ENV_VAR);
        Process process;
        try {
            Files.createDirectories(workingDirectory);
            pb.directory(workingDirectory.toFile());
            process = pb.start();
        } catch (IOException e) {
            throw new RuntimeException("Failed to start AI CLI " + command + ": " + e.getMessage(), e);
        }

        CompletableFuture<String> stdout = drain(process.getInputStream());
        CompletableFuture<String> stderr = drain(process.getErrorStream());
        CompletableFuture.runAsync(() -> writeStdin(process.getOutputStream(), prompt), IO);

        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                kill(process);
                throw new RuntimeException("AI CLI " + command.get(0) + " timed out after "
                        + timeoutSeconds + "s"
                        + stderrSuffix(stderr.completeOnTimeout("", 1, TimeUnit.SECONDS).join()));
            }
        } catch (InterruptedException e) {
            kill(process);
            Thread.currentThread().interrupt();
            throw new RuntimeException("AI CLI " + command.get(0) + " was interrupted", e);
        }

        String out = stdout.join();
        String err = stderr.join();
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            throw new RuntimeException("AI CLI " + command.get(0) + " exited with code " + exitCode
                    + stderrSuffix(err));
        }
        if (out.isBlank()) {
            throw new RuntimeException("AI CLI " + command.get(0) + " returned no output"
                    + stderrSuffix(err));
        }
        return out.strip();
    }

    private static CompletableFuture<String> drain(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            try (stream) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        }, IO);
    }

    private static void writeStdin(OutputStream stdin, String prompt) {
        try (stdin) {
            stdin.write(prompt.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // Child exited or closed stdin early; its exit code and stderr tell the story.
        }
    }

    private static void kill(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String stderrSuffix(String stderr) {
        String trimmed = stderr == null ? "" : stderr.strip();
        if (trimmed.isEmpty()) {
            return "";
        }
        return ": " + (trimmed.length() > STDERR_TAIL_CHARS
                ? "…" + trimmed.substring(trimmed.length() - STDERR_TAIL_CHARS)
                : trimmed);
    }
}
