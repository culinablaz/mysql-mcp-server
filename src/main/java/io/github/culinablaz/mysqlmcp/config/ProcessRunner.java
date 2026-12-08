package io.github.culinablaz.mysqlmcp.config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Runs a helper program (a password command, the macOS {@code security} tool, {@code secret-tool}).
 * All three streams stay pipes: under stdio, inheriting stdin or stdout would let the program
 * read or corrupt the MCP protocol stream. Secrets go in through stdin, never through arguments,
 * which other users can see in the process list.
 */
@FunctionalInterface
public interface ProcessRunner {

    /** Output of a finished process. {@code stderr} is cut to 4 KB. */
    record Result(int exitCode, byte[] stdout, String stderr) {

        public String stdoutText() {
            return new String(stdout, StandardCharsets.UTF_8);
        }

        /** First line of stderr, for error messages. */
        public String firstErrorLine() {
            return stderr.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("");
        }
    }

    /**
     * Runs {@code argv}, writes {@code stdin} (may be {@code null}) and waits up to {@code timeout}.
     *
     * @throws IOException when the program cannot start, or does not finish in time
     */
    Result run(List<String> argv, byte[] stdin, Duration timeout) throws IOException;

    /** Runs real processes. */
    static ProcessRunner system() {
        return ProcessRunner::runProcess;
    }

    private static Result runProcess(List<String> argv, byte[] stdin, Duration timeout) throws IOException {
        Process process = new ProcessBuilder(argv).start();
        try {
            CompletableFuture<byte[]> out = readAsync(process.getInputStream(), 64 * 1024);
            CompletableFuture<byte[]> err = readAsync(process.getErrorStream(), 4096);
            try (OutputStream in = process.getOutputStream()) {
                if (stdin != null) {
                    in.write(stdin);
                }
            } catch (IOException e) {
                // The program may exit without reading its input; its exit status decides.
            }
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                throw new IOException(argv.get(0) + " did not finish within " + timeout.toSeconds() + " seconds");
            }
            return new Result(process.exitValue(), out.get(5, TimeUnit.SECONDS),
                    new String(err.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new InterruptedIOException("interrupted while waiting for " + argv.get(0));
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            process.destroyForcibly();
            throw new IOException("could not read the output of " + argv.get(0));
        }
    }

    private static CompletableFuture<byte[]> readAsync(InputStream in, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            try (in) {
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (buffer.size() < limit) {
                        buffer.write(chunk, 0, Math.min(n, limit - buffer.size()));
                    }
                }
            } catch (IOException e) {
                // A broken pipe only shortens the output; the exit status decides success.
            }
            return buffer.toByteArray();
        });
    }
}
