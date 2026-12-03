package io.exoreaction.synthesis.cli;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code watch --daemon} hand-off between the launching process and the background watcher.
 *
 * <p>The real child is {@code synthesis watch} in foreground mode, which refuses to start when
 * {@code daemon.pid} names a live process and otherwise writes its own PID. The fake child below
 * is a shell script with exactly that contract, so these tests need no Synthesis JAR.
 */
@DisabledOnOs(OS.WINDOWS)
class WatchCommandDaemonTest {

    /** Mirrors runForeground: refuse if daemon.pid names a live process, else claim it and keep running. */
    private static final String FOREGROUND_WATCHER = """
            sleep 0.3
            if [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null; then
              echo "A watcher daemon is already running for this workspace (PID: $(cat "$PIDFILE"))."
              exit 1
            fi
            echo $$ > "$PIDFILE"
            sleep 30
            """;

    @TempDir
    Path workspace;

    private final AtomicReference<Process> child = new AtomicReference<>();

    @AfterEach
    void killChild() {
        Process p = child.get();
        if (p != null) p.destroyForcibly();
    }

    private WatchCommand commandLaunching(String script, Path pidFile) {
        WatchCommand cmd = new WatchCommand();
        cmd.daemonLauncher = (command, logFile) -> {
            ProcessBuilder pb = new ProcessBuilder("sh", "-c", script);
            pb.environment().put("PIDFILE", pidFile.toString());
            pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
            pb.redirectErrorStream(true);
            Process p = pb.start();
            child.set(p);
            return p;
        };
        return cmd;
    }

    private Path pidFile() throws IOException {
        Path dir = Files.createDirectories(workspace.resolve(".synthesis"));
        return dir.resolve(WatchCommand.PID_FILE_NAME);
    }

    @Test
    void daemonStartLeavesARunningWatcherThatOwnsThePidFile() throws Exception {
        Path pidFile = pidFile();
        WatchCommand cmd = commandLaunching(FOREGROUND_WATCHER, pidFile);

        int rc = cmd.handleDaemonStart(workspace, pidFile);

        assertEquals(0, rc);
        Thread.sleep(1000); // past the watcher's own startup check
        Process p = child.get();
        assertTrue(p.isAlive(), "watcher exited during startup, see "
                + Files.readString(pidFile.resolveSibling("daemon.log")));
        assertEquals(Optional.of(p.pid()), WatchCommand.readPid(pidFile));
    }

    @Test
    void daemonStartFailsWhenWatcherExitsBeforeClaimingPidFile() throws Exception {
        Path pidFile = pidFile();
        WatchCommand cmd = commandLaunching("exit 3", pidFile);

        int rc = cmd.handleDaemonStart(workspace, pidFile);

        assertEquals(1, rc, "a watcher that died during startup must not be reported as started");
        assertFalse(Files.exists(pidFile), "no PID file may be left for a process that never ran");
    }
}
