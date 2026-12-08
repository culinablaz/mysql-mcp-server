package io.github.culinablaz.mysqlmcp.ui;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.mysqlmcp.config.ProcessRunner;
import io.github.culinablaz.mysqlmcp.config.SecretResolver;
import io.github.culinablaz.mysqlmcp.config.SecretStore;

/** {@code --ui}: runs the local setup UI until it is closed. */
public final class SetupUi {

    private static final Logger LOG = LoggerFactory.getLogger(SetupUi.class);
    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(30);

    private SetupUi() {
    }

    /**
     * Starts the UI, prints its one-time link to {@code console}, optionally opens the browser,
     * and blocks until the UI stops.
     */
    public static int run(Path configFile, int port, boolean openBrowser, PrintStream console) throws IOException {
        Optional<SecretStore> store = SecretStore.detect();
        SecretResolver resolver = new SecretResolver(System.getenv(), Duration.ofSeconds(60), LOG::warn,
                ProcessRunner.system(), store);
        UiApi api = new UiApi(ConfigDocument.load(configFile), store, resolver, ClientSetup.detect(configFile));
        CountDownLatch closed = new CountDownLatch(1);
        UiServer server = UiServer.start(api, port, IDLE_TIMEOUT, closed::countDown);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "ui-shutdown"));
        console.println("mysql-mcp-server setup UI");
        console.println("  Config:    " + configFile.toAbsolutePath());
        console.println("  Passwords: " + store.map(SecretStore::name)
                .orElse("protected files (no OS password store found)"));
        console.println();
        console.println("Open this link (it works once; only this computer can reach it):");
        console.println("  " + server.url());
        console.println();
        console.println("Close the page with the Close button, or press Ctrl+C here.");
        if (openBrowser) {
            open(server.url());
        }
        try {
            closed.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        console.println("Setup UI stopped.");
        return 0;
    }

    /** Opens the default browser without touching AWT, which would add a Dock icon on macOS. */
    private static void open(String url) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        List<String> command;
        if (os.startsWith("mac")) {
            command = List.of("/usr/bin/open", url);
        } else if (os.startsWith("windows")) {
            command = List.of("rundll32", "url.dll,FileProtocolHandler", url);
        } else if (Files.isExecutable(Path.of("/usr/bin/xdg-open"))) {
            command = List.of("/usr/bin/xdg-open", url);
        } else {
            return;
        }
        try {
            new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException e) {
            // The link is printed; opening the browser is only a convenience.
        }
    }
}
