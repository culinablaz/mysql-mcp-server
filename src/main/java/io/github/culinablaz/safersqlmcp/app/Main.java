package io.github.culinablaz.safersqlmcp.app;

import java.io.Console;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.audit.AuditLog;
import io.github.culinablaz.safersqlmcp.config.ConfigApproval;
import io.github.culinablaz.safersqlmcp.config.ConfigException;
import io.github.culinablaz.safersqlmcp.config.ConfigGuard;
import io.github.culinablaz.safersqlmcp.config.ConfigLoader;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.config.Paths;
import io.github.culinablaz.safersqlmcp.config.SecretResolver;
import io.github.culinablaz.safersqlmcp.config.ServerConfig;
import io.github.culinablaz.safersqlmcp.db.ConnectionRegistry;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.exec.QueryExecutor;
import io.github.culinablaz.safersqlmcp.mcp.CancelWatch;
import io.github.culinablaz.safersqlmcp.mcp.McpServerFactory;
import io.github.culinablaz.safersqlmcp.tools.AbstractTool;
import io.github.culinablaz.safersqlmcp.tools.ExecuteDdlTool;
import io.github.culinablaz.safersqlmcp.tools.ExecuteWriteTool;
import io.github.culinablaz.safersqlmcp.tools.ServerNotices;
import io.github.culinablaz.safersqlmcp.tools.ToolContext;
import io.github.culinablaz.safersqlmcp.tools.Tools;
import io.github.culinablaz.safersqlmcp.ui.Browser;
import io.github.culinablaz.safersqlmcp.ui.SetupService;
import io.github.culinablaz.safersqlmcp.ui.SetupUi;
import io.modelcontextprotocol.server.McpSyncServer;

/** Entry point: reads the config, opens the pools, and serves MCP over stdio. */
public final class Main {

    /** Exit codes. */
    static final int OK = 0;
    static final int USAGE_ERROR = 64;
    static final int CONFIG_ERROR = 78;
    static final int GRANT_CHECK_FAILED = 77;

    private static final Duration STARTUP_PROBE_WAIT = Duration.ofSeconds(3);
    /** How long propose_connection waits for the user before it answers "pending". */
    private static final Duration PROPOSAL_WAIT = Duration.ofMinutes(3);
    /** How often the config file is checked; a change applies after two equal checks (about a second). */
    private static final Duration CONFIG_POLL = Duration.ofMillis(500);

    private Main() {
    }

    public static void main(String[] args) {
        // stdout belongs to the protocol. Keep a handle on the real stdout for the transport and
        // send anything else that prints to System.out (libraries, stray debugging) to stderr.
        OutputStream protocolOut = new FileOutputStream(FileDescriptor.out);
        System.setOut(System.err);
        int code = run(args, System.in, protocolOut, terminal());
        System.exit(code);
    }

    /** Whether a person runs this in a terminal: stdin and stdout are a terminal, not an editor's pipes. */
    static boolean terminal() {
        Console console = System.console();
        return console != null && console.isTerminal();
    }

    static int run(String[] args, InputStream in, OutputStream protocolOut) {
        return run(args, in, protocolOut, false);
    }

    /** @param terminal whether a person runs it in a terminal, so no command means the setup page */
    static int run(String[] args, InputStream in, OutputStream protocolOut, boolean terminal) {
        Logger log = LoggerFactory.getLogger(Main.class);
        CliArgs cli;
        try {
            cli = CliArgs.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("safer-sql-mcp: " + e.getMessage());
            System.err.print(CliArgs.USAGE);
            return USAGE_ERROR;
        }
        PrintStream console = new PrintStream(protocolOut, true, StandardCharsets.UTF_8);
        if (cli.help()) {
            console.print(CliArgs.USAGE);
            return OK;
        }
        if (cli.version()) {
            console.println("safer-sql-mcp " + Version.get());
            return OK;
        }
        if (cli.setup(terminal)) {
            Path file = cli.config() != null ? Paths.expandHome(cli.config()) : Paths.defaultConfigFile();
            try {
                return SetupUi.run(file, cli.uiPort(), cli.openBrowser(), console);
            } catch (IOException e) {
                log.error("Cannot start the setup UI: {}", e.getMessage());
                return CONFIG_ERROR;
            }
        }

        Path configFile = cli.config() != null ? Paths.expandHome(cli.config()) : Paths.defaultConfigFile();
        ServerConfig config;
        ConnectionRegistry opened;
        ServerNotices notices = new ServerNotices();
        SecretResolver secrets = new SecretResolver();
        Set<String> held = Set.of();
        try {
            if (!cli.check() && Files.notExists(configFile)) {
                // First run: start anyway, so the agent can open the setup page with open_setup.
                log.info("No config file at {} yet; starting without connections. Add one with `safer-sql-mcp setup`, or ask the "
                        + "agent to open the setup page.", configFile);
                config = ServerConfig.empty(configFile);
                recordNoConfig(configFile, log);
            } else {
                config = new ConfigLoader().load(configFile);
                ConfigGuard.Result guarded = confirmedPart(configFile, config, cli.check(), log);
                notices.changesWaiting(!guarded.waiting().isEmpty());
                config = guarded.config();
                held = guarded.held();
            }
        } catch (ConfigException e) {
            log.error("Config error: {}", e.getMessage());
            if (cli.check()) {
                return CONFIG_ERROR;
            }
            // An editor shows a server that exits as failed, and hides this message. Start without connections
            // instead, so the agent can tell the user and open the setup page; the file is applied once it loads.
            log.error("Starting without connections. Fix {} (the setup page, `safer-sql-mcp setup`, shows what is wrong); the "
                    + "running server picks the fix up without a restart.", configFile);
            config = ServerConfig.empty(configFile);
            notices.configNotLoadedAtStart();
        }
        try {
            opened = ConnectionRegistry.open(config, secrets);
        } catch (ConfigException e) {
            log.error("Config error: {}", e.getMessage());
            if (cli.check()) {
                return CONFIG_ERROR;
            }
            // A password that cannot be read takes out its own connection, not the others.
            opened = new ConnectionRegistry(List.of());
            notices.notLoaded(opened.update(config, secrets).failed().keySet());
        }
        ConnectionRegistry registry = opened;
        registry.onHold(held);

        Duration probeWait = cli.check() ? Duration.ofSeconds(60) : STARTUP_PROBE_WAIT;
        // A tunnel starts on first use, or here when the user runs --check.
        List<ProfileRuntime> blocked = registry.probeAll(probeWait, cli.check());
        if (!blocked.isEmpty()) {
            for (ProfileRuntime runtime : blocked) {
                log.error(runtime.blockedReason());
            }
            log.error("Refusing to start: fix the grants or the profile, then start again.");
            registry.close();
            return GRANT_CHECK_FAILED;
        }
        if (cli.check()) {
            return check(config, !held.isEmpty(), registry, log);
        }

        AuditLog audit;
        try {
            audit = AuditLog.open(config.audit());
        } catch (IOException e) {
            log.error("Cannot open the audit log {}: {}", config.audit().file(), e.getMessage());
            registry.close();
            return CONFIG_ERROR;
        }

        SetupService setup = new SetupService(configFile, secrets, Browser.system(), PROPOSAL_WAIT);
        setup.proposalsEnabled(config.setup().agentProposals());
        setup.approvesInEditor(config.setup().approveInEditor());
        setup.approvesInChat(config.setup().approveInChat(), true);
        ToolContext context = new ToolContext(registry, new QueryExecutor(), audit, setup, notices);
        List<AbstractTool> tools = Tools.create(context);
        CountDownLatch inputClosed = new CountDownLatch(1);
        // A change waiting for the user's approval is withdrawn when the client stops waiting for it.
        InputStream watched = new CancelWatch(new EofSignal(in, inputClosed),
                Set.of(ExecuteWriteTool.NAME, ExecuteDdlTool.NAME), setup::withdrawChange);
        McpSyncServer server = McpServerFactory.stdio(watched, protocolOut, tools, setup.card() != null,
                Version.get());
        LiveConfig live = new LiveConfig(configFile, config, registry, secrets, context, setup, server, tools);
        setup.onSaved(live::reload);
        live.watch(CONFIG_POLL);
        log.info("safer-sql-mcp {} ready on stdio: {} connection(s), tools: {}{}", Version.get(),
                config.connections().size(), tools.stream().map(t -> t.definition().name()).toList(),
                config.audit().enabled() ? ", audit log " + config.audit().file() : "");

        AtomicBoolean stopped = new AtomicBoolean();
        Runnable shutdown = () -> {
            if (stopped.compareAndSet(false, true)) {
                live.close();
                setup.close();
                try {
                    server.closeGracefully();
                } catch (RuntimeException e) {
                    log.debug("Closing the MCP session: {}", e.toString());
                }
                registry.close();
                audit.close();
            }
        };
        Runtime.getRuntime().addShutdownHook(new Thread(shutdown, "shutdown"));
        try {
            inputClosed.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.info("stdin closed; shutting down");
        shutdown.run();
        return OK;
    }

    /**
     * What of the config file may run. The first time, the file is recorded as confirmed. After that,
     * changes made outside the setup page that give the agent more wait for the user, also across a
     * restart: they apply once confirmed in the setup page.
     *
     * @param checkOnly for {@code --check}, which shows what the server would run and records nothing
     */
    private static ConfigGuard.Result confirmedPart(Path configFile, ServerConfig config, boolean checkOnly, Logger log)
            throws ConfigException {
        String text;
        try {
            text = Files.readString(configFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ConfigException("cannot read config file " + configFile + ": " + e.getMessage());
        }
        ConfigApproval approval = new ConfigApproval(configFile);
        ConfigGuard.Result guarded = checkOnly ? ConfigGuard.compare(text, config, null, approval.read())
                : ConfigGuard.guard(text, config, null, approval);
        if (!guarded.waiting().isEmpty()) {
            log.warn("Changes in {} made outside the setup page wait for you to confirm them there (`safer-sql-mcp setup`): {}",
                    configFile, guarded.waiting());
        }
        return guarded;
    }

    /** With no config at the first start, one that appears later is an edit: it waits for the user, also after a restart. */
    private static void recordNoConfig(Path configFile, Logger log) {
        ConfigApproval approval = new ConfigApproval(configFile);
        if (approval.read() == null) {
            try {
                approval.approve("");
            } catch (IOException e) {
                log.warn("Could not record that there is no config yet: {}", e.getMessage());
            }
        }
    }

    private static int check(ServerConfig config, boolean held, ConnectionRegistry registry, Logger log) {
        if (config.connections().isEmpty()) {
            log.error(held ? "Every connection in {} waits for you to confirm it. Do that with `safer-sql-mcp setup`."
                    : "Config {} has no connections yet. Add one with `safer-sql-mcp setup`.", config.source());
            registry.close();
            return CONFIG_ERROR;
        }
        boolean allGood = true;
        for (ProfileRuntime runtime : registry.all()) {
            ConnectionProfile p = runtime.profile();
            switch (runtime.grantState()) {
                case VERIFIED -> log.info("OK   {} ({}): {}", p.name(), p.access(), runtime.serverVersion());
                case BLOCKED -> {
                    allGood = false;
                    log.error("FAIL {}: {}", p.name(), runtime.blockedReason());
                }
                case UNCHECKED -> {
                    allGood = false;
                    log.error("FAIL {}: could not connect (see the warning above)", p.name());
                }
            }
        }
        log.info("Config {} checked: {}", config.source(), allGood ? "all connections OK" : "problems found");
        registry.close();
        return allGood ? OK : CONFIG_ERROR;
    }

    /** Passes input through and counts down a latch when the client closes stdin. */
    static final class EofSignal extends FilterInputStream {
        private final CountDownLatch latch;

        EofSignal(InputStream in, CountDownLatch latch) {
            super(in);
            this.latch = latch;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b < 0) {
                latch.countDown();
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            int n;
            try {
                n = super.read(buf, off, len);
            } catch (IOException e) {
                latch.countDown();
                throw e;
            }
            if (n < 0) {
                latch.countDown();
            }
            return n;
        }
    }
}
