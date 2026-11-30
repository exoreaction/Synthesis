package io.exoreaction.synthesis.ai;

import io.exoreaction.synthesis.config.SynthesisConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link CliAiClient} using plain shell commands instead of a real AI CLI.
 */
class CliAiClientTest {

    @TempDir
    Path tempDir;

    private static CliAiClient client(long timeoutSeconds, String... argv) {
        return new CliAiClient(List.of(argv), timeoutSeconds);
    }

    @Test
    void promptGoesThroughStdinToStdout() {
        assertEquals("hello from stdin", client(10, "cat").generate("hello from stdin", 100));
    }

    @Test
    void generateWithMetaIsNeverTruncated() {
        AiClient.GenerationResult result = client(10, "cat").generateWithMeta("abc", 1, 0.0);
        assertEquals("abc", result.content());
        assertFalse(result.truncated());
    }

    @Test
    void nonZeroExitThrowsWithStderr() {
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> client(10, "sh", "-c", "echo boom-stderr >&2; exit 3").generate("x", 10));
        assertTrue(e.getMessage().contains("exited with code 3"), e.getMessage());
        assertTrue(e.getMessage().contains("boom-stderr"), e.getMessage());
    }

    @Test
    void emptyStdoutThrows() {
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> client(10, "sh", "-c", "cat >/dev/null; echo only-stderr >&2").generate("x", 10));
        assertTrue(e.getMessage().contains("no output"), e.getMessage());
        assertTrue(e.getMessage().contains("only-stderr"), e.getMessage());
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void timeoutKillsProcess() {
        long start = System.nanoTime();
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> client(1, "sh", "-c", "sleep 30").generate("x", 10));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(e.getMessage().contains("timed out after 1s"), e.getMessage());
        assertTrue(elapsedMs < 10_000, "took " + elapsedMs + "ms");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void largeOutputAndStderrDoNotDeadlock() {
        String script = "head -c 2000000 /dev/zero | tr '\\0' 'a'; "
                + "head -c 2000000 /dev/zero | tr '\\0' 'e' >&2";
        String out = client(20, "sh", "-c", script).generate("x", 10);
        assertEquals(2_000_000, out.length());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void largePromptIsEchoedWithoutDeadlock() {
        String prompt = "p".repeat(2_000_000);
        assertEquals(prompt, client(20, "cat").generate(prompt, 10));
    }

    @Test
    void anthropicApiKeyIsStrippedFromEnvironment() {
        String out = client(10, "sh", "-c", "echo ${ANTHROPIC_API_KEY:-unset}").generate("x", 10);
        assertEquals("unset", out);
    }

    @Test
    void generateFromImageIsUnsupported() {
        CliAiClient c = client(10, "cat");
        assertFalse(c.supportsVision());
        assertThrows(UnsupportedOperationException.class,
                () -> c.generateFromImage(tempDir.resolve("x.png"), "describe", 10));
    }

    @Test
    void getModelPrefersModelFlag() {
        assertEquals("haiku", client(10, "claude", "-p", "--model", "haiku").getModel());
        assertEquals("pi -p", client(10, "pi", "-p").getModel());
    }

    @Test
    void commandAvailability() throws Exception {
        assertTrue(CliAiClient.isCommandAvailable(List.of("sh", "-c", "true")));
        assertFalse(CliAiClient.isCommandAvailable(List.of("definitely-not-a-command-xyz")));
        assertFalse(CliAiClient.isCommandAvailable(List.of()));
        assertFalse(CliAiClient.isCommandAvailable(null));

        Path script = tempDir.resolve("fake-ai");
        Files.writeString(script, "#!/bin/sh\ncat\n");
        assertFalse(CliAiClient.isCommandAvailable(List.of(script.toString())));
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertTrue(CliAiClient.isCommandAvailable(List.of(script.toString())));
        assertEquals(script, CliAiClient.resolveExecutable("fake-ai", tempDir.toString()).orElseThrow());
    }

    @Test
    void createRespectsEnabledFlagAndCommand() {
        SynthesisConfig.AiConfig config = new SynthesisConfig.AiConfig();
        config.setProvider("cli");
        config.setCommand(List.of("cat"));
        config.setTimeoutSeconds(42);

        assertTrue(CliAiClient.create(config).isEmpty());
        assertTrue(CliAiClient.createIfAvailable(config).isPresent());

        config.setEnabled(true);
        CliAiClient created = assertInstanceOf(CliAiClient.class, CliAiClient.create(config).orElseThrow());
        assertEquals(List.of("cat"), created.getCommand());

        config.setCommand(List.of("definitely-not-a-command-xyz"));
        assertTrue(CliAiClient.create(config).isEmpty());
    }

    @Test
    void runsInConfiguredWorkingDirectory() throws Exception {
        CliAiClient c = new CliAiClient(List.of("sh", "-c", "pwd -P"), 10, tempDir.toString());
        assertEquals(tempDir.toRealPath().toString(), c.generate("", 10).trim());
    }

    @Test
    void defaultsToNeutralTempDirectoryNotCallerCwd() throws Exception {
        CliAiClient c = new CliAiClient(List.of("sh", "-c", "pwd -P"), 10, null);
        String cwd = c.generate("", 10).trim();
        assertEquals(CliAiClient.defaultWorkingDirectory().toRealPath().toString(), cwd);
        assertNotEquals(Path.of("").toAbsolutePath().toRealPath().toString(), cwd);
    }

    @Test
    void workingDirectoryIsReadFromConfig() {
        SynthesisConfig.AiConfig config = new SynthesisConfig.AiConfig();
        config.setCommand(List.of("cat"));
        config.setWorkingDirectory(tempDir.toString());
        CliAiClient c = (CliAiClient) CliAiClient.createIfAvailable(config).orElseThrow();
        assertEquals(tempDir, c.workingDirectory());
    }
}
