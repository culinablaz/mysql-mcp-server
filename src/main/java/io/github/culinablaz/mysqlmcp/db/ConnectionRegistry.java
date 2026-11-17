package io.github.culinablaz.mysqlmcp.db;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.mysqlmcp.config.ConfigException;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.config.SecretResolver;
import io.github.culinablaz.mysqlmcp.config.ServerConfig;
import io.github.culinablaz.mysqlmcp.sql.SqlPolicy;
import io.github.culinablaz.mysqlmcp.sql.StatementClassifier;

/** All connection profiles by name. */
public final class ConnectionRegistry implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ConnectionRegistry.class);

    /** Probes block on the network, one thread each; daemon threads so they never hold the JVM open. */
    private static final ExecutorService PROBES = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "probe");
        t.setDaemon(true);
        return t;
    });

    private final Map<String, ProfileRuntime> profiles;

    public ConnectionRegistry(Collection<ProfileRuntime> profiles) {
        Map<String, ProfileRuntime> map = new LinkedHashMap<>();
        profiles.forEach(p -> map.put(p.name(), p));
        this.profiles = map;
    }

    /** Resolves every profile's password and creates its pool. Nothing connects yet. */
    public static ConnectionRegistry open(ServerConfig config, SecretResolver secrets, StatementClassifier classifier)
            throws ConfigException {
        List<ProfileRuntime> runtimes = new ArrayList<>();
        try {
            for (ConnectionProfile profile : config.connections().values()) {
                String password = secrets.resolve(profile.password(), "connections." + profile.name() + ".password");
                runtimes.add(new ProfileRuntime(profile, DataSourceFactory.create(profile, password),
                        new SqlPolicy(classifier, profile)));
            }
        } catch (ConfigException e) {
            runtimes.forEach(ProfileRuntime::close);
            throw e;
        }
        return new ConnectionRegistry(runtimes);
    }

    public ProfileRuntime get(String name) throws ConnectionUnavailableException {
        ProfileRuntime runtime = name == null ? null : profiles.get(name);
        if (runtime == null) {
            throw new ConnectionUnavailableException("Unknown connection '" + name + "'. Available connections: "
                    + String.join(", ", profiles.keySet()) + ".");
        }
        return runtime;
    }

    public Collection<ProfileRuntime> all() {
        return profiles.values();
    }

    /**
     * Probes every profile in parallel and waits up to {@code timeout}. Unreachable databases are
     * logged and probed again on first use.
     *
     * @return profiles the grant check disabled
     */
    public List<ProfileRuntime> probeAll(Duration timeout) {
        Map<ProfileRuntime, CompletableFuture<Void>> futures = new LinkedHashMap<>();
        for (ProfileRuntime runtime : profiles.values()) {
            futures.put(runtime, CompletableFuture.runAsync(() -> {
                try {
                    runtime.probe();
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            }, PROBES));
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        List<ProfileRuntime> blocked = new ArrayList<>();
        for (Map.Entry<ProfileRuntime, CompletableFuture<Void>> entry : futures.entrySet()) {
            ProfileRuntime runtime = entry.getKey();
            try {
                entry.getValue().get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                LOG.info("Connection '{}': MySQL {} ({})", runtime.name(), runtime.serverVersion(),
                        runtime.profile().access());
            } catch (TimeoutException e) {
                LOG.warn("Connection '{}': no answer within {} s at startup; it will be checked on first use.",
                        runtime.name(), timeout.toSeconds());
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null && e.getCause().getCause() != null
                        ? e.getCause().getCause() : e.getCause();
                LOG.warn("Connection '{}': could not connect at startup ({}); it will be checked on first use.",
                        runtime.name(), ErrorMessages.connectionProblem(cause));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (runtime.grantState() == ProfileRuntime.GrantState.BLOCKED) {
                blocked.add(runtime);
            }
        }
        return blocked;
    }

    @Override
    public void close() {
        profiles.values().forEach(ProfileRuntime::close);
    }
}
