package io.github.culinablaz.safersqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

/** Runs the setup page's own tests ({@code src/test/js}) with Node; skipped where Node 20 or later is missing. */
class ConnectionFormScriptTest {

    private record Result(int exit, String output) {
    }

    @Test
    void theFormsRulesHoldInJavaScript() throws Exception {
        Result version;
        try {
            version = run("node", "--version");
        } catch (IOException e) {
            assumeTrue(false, "node is not installed");
            return;
        }
        assumeTrue(version.exit() == 0 && Integer.parseInt(version.output().strip().replaceAll("^v(\\d+).*", "$1")) >= 20,
                "needs Node 20 or later, found " + version.output().strip());
        Result tests = run("node", "--test", "src/test/js/connection.test.mjs");
        assertThat(tests.exit()).as(tests.output()).isZero();
    }

    private static Result run(String... command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Result(p.exitValue(), output);
    }
}
