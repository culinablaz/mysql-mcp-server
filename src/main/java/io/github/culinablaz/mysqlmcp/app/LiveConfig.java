package io.github.culinablaz.mysqlmcp.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.mysqlmcp.config.ConfigException;
import io.github.culinablaz.mysqlmcp.config.ConfigLoader;
import io.github.culinablaz.mysqlmcp.config.SecretResolver;
import io.github.culinablaz.mysqlmcp.config.ServerConfig;
import io.github.culinablaz.mysqlmcp.db.ConnectionRegistry;
import io.github.culinablaz.mysqlmcp.sql.StatementClassifier;
import io.github.culinablaz.mysqlmcp.tools.AbstractTool;
import io.github.culinablaz.mysqlmcp.tools.ToolContext;
import io.github.culinablaz.mysqlmcp.tools.Tools;
import io.github.culinablaz.mysqlmcp.ui.SetupService;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * Keeps the running server in step with the config file, so a connection saved in the setup page
 * (or in a text editor) can be used without restarting the client: the registry gets the new
 * connections, the tools get new {@code connection} lists, and the client is told the tool list
 * changed. A config that does not load is ignored, and the server keeps the last good one.
 */
final class LiveConfig implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(LiveConfig.class);
    private static final Duration PROBE_WAIT = Duration.ofSeconds(10);

    private final Path file;
    private final ConnectionRegistry registry;
    private final SecretResolver secrets;
    private final StatementClassifier classifier;
    private final ToolContext context;
    private final SetupService setup;
    private final McpSyncServer server;
    private final Map<String, McpSchema.Tool> registered = new LinkedHashMap<>();
    private final ScheduledExecutorService watcher = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "config-watch");
        t.setDaemon(true);
        return t;
    });
    private String seenText;

    LiveConfig(Path file, ConnectionRegistry registry, SecretResolver secrets, StatementClassifier classifier,
            ToolContext context, SetupService setup, McpSyncServer server, List<AbstractTool> tools) {
        this.file = file;
        this.registry = registry;
        this.secrets = secrets;
        this.classifier = classifier;
        this.context = context;
        this.setup = setup;
        this.server = server;
        tools.forEach(t -> registered.put(t.definition().name(), t.definition()));
        this.seenText = read();
    }

    /** Checks the file every {@code interval} and reloads it when its text changed. */
    void watch(Duration interval) {
        watcher.scheduleWithFixedDelay(() -> {
            try {
                if (!Objects.equals(read(), seenText)) {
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
        seenText = text;
        ServerConfig config;
        try {
            config = text == null ? ServerConfig.empty(file) : new ConfigLoader().parse(text, file);
        } catch (ConfigException e) {
            LOG.warn("The changed config was not applied: {}", e.getMessage());
            context.notices().configLoaded(false);
            return Map.of("config", e.getMessage());
        }
        context.notices().configLoaded(true);
        ConnectionRegistry.Update update = registry.update(config, secrets, classifier);
        setup.proposalsEnabled(config.setup().agentProposals());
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

    private String read() {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            return seenText;
        }
    }

    @Override
    public void close() {
        watcher.shutdownNow();
    }
}
