package io.github.culinablaz.safersqlmcp.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.config.ConfigApproval;
import io.github.culinablaz.safersqlmcp.config.ConfigException;
import io.github.culinablaz.safersqlmcp.config.ConfigGuard;
import io.github.culinablaz.safersqlmcp.config.ConfigLoader;
import io.github.culinablaz.safersqlmcp.config.SecretResolver;
import io.github.culinablaz.safersqlmcp.config.ServerConfig;
import io.github.culinablaz.safersqlmcp.db.ConnectionRegistry;
import io.github.culinablaz.safersqlmcp.tools.AbstractTool;
import io.github.culinablaz.safersqlmcp.tools.ToolContext;
import io.github.culinablaz.safersqlmcp.tools.Tools;
import io.github.culinablaz.safersqlmcp.ui.SetupService;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * Keeps the running server in step with the config file, so a connection saved in the setup page
 * (or in a text editor) can be used without restarting the client: the registry gets the new
 * connections, which the tools look up by name when they are called. The tool list itself does not
 * depend on the connections ({@link Tools}), since many clients never reread it; when it does change
 * ({@code propose_connection} turned on or off), the client is told. The file may be edited by anyone with file access, the agent included, so:
 * <ul>
 * <li>a config the user confirmed in the setup page applies as it is; in any other, a change that
 * gives the agent more waits for that confirmation ({@link ConfigGuard});
 * <li>a config that does not load, or a missing or empty file, is ignored and the server keeps what
 * it has; the agent is told, without details;
 * <li>a change is applied only once the file has stayed the same for one more check, so a file
 * caught half-written is not applied.
 * </ul>
 */
final class LiveConfig implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(LiveConfig.class);
    private static final Duration PROBE_WAIT = Duration.ofSeconds(10);

    private final Path file;
    private final ConnectionRegistry registry;
    private final SecretResolver secrets;
    private final ToolContext context;
    private final SetupService setup;
    private final McpSyncServer server;
    private final Map<String, McpSchema.Tool> registered = new LinkedHashMap<>();
    private final ScheduledExecutorService watcher = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "config-watch");
        t.setDaemon(true);
        return t;
    });
    private final ConfigApproval approval;
    private ServerConfig running;
    /** The file's text and the approval record as last applied. */
    private String seen;
    /** What the last check saw, if it differed from {@link #seen}. */
    private String pending;
    /** The file's text as last read, kept when the file cannot be read for a moment. */
    private String lastText;
    /** The last config text the user confirmed, put back if its record goes missing or is changed. */
    private String confirmed;
    /**
     * Set when the server started with a file that did not load and no record of a confirmed config: the
     * first text that loads is then recorded as the user's, exactly as a start with that file would have.
     */
    private boolean recordFirstLoad;

    LiveConfig(Path file, ServerConfig running, ConnectionRegistry registry, SecretResolver secrets,
            ToolContext context, SetupService setup, McpSyncServer server,
            List<AbstractTool> tools, boolean recordFirstLoad) {
        this.file = file;
        this.registry = registry;
        this.secrets = secrets;
        this.context = context;
        this.setup = setup;
        this.server = server;
        tools.forEach(t -> registered.put(t.definition().name(), t.definition()));
        this.approval = new ConfigApproval(file);
        this.running = running;
        this.recordFirstLoad = recordFirstLoad;
        ConfigApproval.Record record = approval.read();
        this.confirmed = record.state() == ConfigApproval.State.VALID ? record.text() : null;
        this.seen = observe();
    }

    /** Checks the file every {@code interval} and reloads it when its text changed. */
    void watch(Duration interval) {
        watcher.scheduleWithFixedDelay(() -> {
            try {
                String observed = observe();
                if (observed.equals(seen)) {
                    pending = null;
                } else if (!observed.equals(pending)) {
                    pending = observed; // Wait one more check: the file may be half-written.
                } else {
                    reload();
                }
            } catch (RuntimeException e) {
                LOG.warn("Reloading the config failed", e);
            }
        }, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Applies the config file now.
     *
     * @return connections that could not be loaded, with the reason
     */
    synchronized Map<String, String> reload() {
        String text = read();
        seen = observe(text);
        pending = null;
        boolean blank = text == null || text.isBlank();
        if (blank && !running.connections().isEmpty()) {
            LOG.warn("The config file {} is missing or empty; keeping the {} connection(s) the server has.", file,
                    running.connections().size());
            context.notices().configMissing(true);
            return Map.of("config", "the config file is missing or empty");
        }
        context.notices().configMissing(false);
        ServerConfig next;
        try {
            next = blank ? ServerConfig.empty(file) : new ConfigLoader().parse(text, file);
        } catch (ConfigException e) {
            LOG.warn("The changed config was not applied: {}", e.getMessage());
            context.notices().configLoaded(false);
            return Map.of("config", e.getMessage());
        }
        context.notices().configLoaded(true);
        recordFirstLoad(blank ? null : text);
        keepRecord();
        ConfigGuard.Result guarded = ConfigGuard.guard(blank ? "" : text, next, running, approval);
        if (!guarded.waiting().isEmpty()) {
            LOG.warn("Changes in {} made outside the setup page wait for the user to confirm them there: {}", file,
                    guarded.waiting());
        }
        context.notices().changesWaiting(!guarded.waiting().isEmpty());
        ServerConfig config = guarded.config();
        running = config;
        seen = observe(text);
        ConnectionRegistry.Update update = registry.update(config, secrets);
        context.notices().notLoaded(update.failed().keySet());
        setup.proposalsEnabled(config.setup().agentProposals());
        setup.approvesInEditor(config.setup().approveInEditor());
        int toolChanges = applyTools(Tools.create(context));
        if (update.changed() || toolChanges > 0) {
            LOG.info("Config reloaded: {} connection(s){}{}", registry.all().size(),
                    update.added().isEmpty() ? "" : ", new or changed: "
                            + update.added().stream().map(r -> r.name()).toList(),
                    update.removed().isEmpty() ? "" : ", removed: " + update.removed());
        }
        if (!update.added().isEmpty()) {
            CompletableFuture.runAsync(() -> ConnectionRegistry.probeWithoutTunnels(update.added(), PROBE_WAIT));
        }
        return update.failed();
    }

    private void recordFirstLoad(String text) {
        if (!recordFirstLoad) {
            return;
        }
        if (text == null) {
            return;
        }
        recordFirstLoad = false;
        if (approval.read().state() != ConfigApproval.State.NONE) {
            return;
        }
        try {
            approval.approve(text);
            LOG.info("Recorded {} as confirmed. From now on, changes made outside the setup page that give the "
                    + "agent more wait for your confirmation there.", file);
        } catch (IOException e) {
            LOG.warn("Could not record the config as confirmed: {}", e.getMessage());
        }
    }

    /**
     * Notes the confirmed config, or writes it back when its record was deleted or changed: what the
     * user confirmed stays the measure for edits made elsewhere, whoever removed the record.
     */
    private void keepRecord() {
        ConfigApproval.Record record = approval.read();
        if (record.state() == ConfigApproval.State.VALID) {
            confirmed = record.text();
        } else if (confirmed != null) {
            try {
                approval.approve(confirmed);
                LOG.warn("The record of the settings confirmed in the setup page was {}; it was written again.",
                        record.state() == ConfigApproval.State.NONE ? "deleted" : "changed");
            } catch (IOException e) {
                LOG.warn("Could not write the record of confirmed settings again: {}", e.getMessage());
            }
        }
    }

    /** Registers tools that are new or changed and removes the ones that are gone. */
    private int applyTools(List<AbstractTool> tools) {
        Map<String, AbstractTool> next = new LinkedHashMap<>();
        tools.forEach(t -> next.put(t.definition().name(), t));
        int changes = 0;
        for (String name : List.copyOf(registered.keySet())) {
            if (!next.containsKey(name)) {
                server.removeTool(name);
                registered.remove(name);
                changes++;
            }
        }
        for (AbstractTool tool : next.values()) {
            McpSchema.Tool definition = tool.definition();
            if (!definition.equals(registered.get(definition.name()))) {
                // Replaces a tool of the same name; the SDK tells the client the list changed.
                server.addTool(tool.specification());
                registered.put(definition.name(), definition);
                changes++;
            }
        }
        return changes;
    }

    private String observe() {
        return observe(read());
    }

    private String observe(String text) {
        lastText = text;
        return text + "\u0000" + approval.stamp();
    }

    /** The file's text; {@code null} when it does not exist (an unreadable file counts as unchanged). */
    private String read() {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            return lastText;
        }
    }

    @Override
    public void close() {
        watcher.shutdownNow();
    }
}
