package io.github.culinablaz.mysqlmcp.ui;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import io.github.culinablaz.mysqlmcp.config.SecretResolver;

/** {@code --ui}: runs the local setup UI until it is closed. */
public final class SetupUi {

    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(30);

    private SetupUi() {
    }

    /**
     * Starts the UI, prints its one-time link to {@code console}, optionally opens the browser,
     * and blocks until the UI stops.
     */
    public static int run(Path configFile, int port, boolean openBrowser, PrintStream console) throws IOException {
        ClientSetup client = ClientSetup.detect(configFile);
        UiApi api = new UiApi(ConfigDocument.load(configFile), new SecretResolver(), client, Launcher.detect(client));
        CountDownLatch closed = new CountDownLatch(1);
        UiServer server = UiServer.start(api, port, IDLE_TIMEOUT, closed::countDown);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "ui-shutdown"));
        console.println("mysql-mcp-server setup UI");
        console.println("  Config:    " + configFile.toAbsolutePath());
        console.println();
        console.println("Open this link (it works once; only this computer can reach it):");
        console.println("  " + server.url());
        console.println();
        console.println("Close the page with the Close button, or press Ctrl+C here.");
        if (openBrowser) {
            // The link is printed; opening the browser is only a convenience.
            Browser.system().open(server.url());
        }
        try {
            closed.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        console.println("Setup UI stopped.");
        return 0;
    }
}
