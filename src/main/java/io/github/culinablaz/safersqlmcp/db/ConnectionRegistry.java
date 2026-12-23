package io.github.culinablaz.safersqlmcp.db;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.config.ConfigException;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.config.SecretRef;
import io.github.culinablaz.safersqlmcp.config.SecretResolver;
import io.github.culinablaz.safersqlmcp.config.ServerConfig;

/**
 * All connection profiles by name. {@link #update} swaps in a new config while the server runs:
 * unchanged profiles keep their pools, and replaced ones are closed a little later so calls that
 * are still running can finish.
 */
public final class ConnectionRegistry implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ConnectionRegistry.class);

    /** Probes block on the network, one thread each; daemon threads so they never hold the JVM open. */
    private static final ExecutorService PROBES = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "probe");
        t.setDaemon(true);
        return t;
    });

    /** How long a replaced profile's pool stays open for calls already using it. */
    private static final Duration RETIRE_AFTER = Duration.ofSeconds(60);
    private static final ScheduledExecutorService RETIRE = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "retire-pools");
        t.setDaemon(true);
        return t;
    });

    private volatile Map<String, ProfileRuntime> profiles;
    /** A hash of each profile's password, to notice a changed password file. Never the password. */
    private Map<String, String> fingerprints = Map.of();
    private volatile Set<String> onHold = Set.of();

    public ConnectionRegistry(Collection<ProfileRuntime> profiles) {
        Map<String, ProfileRuntime> map = new LinkedHashMap<>();
        profiles.forEach(p -> map.put(p.name(), p));
        this.profiles = Collections.unmodifiableMap(map);
    }

    /** Resolves every profile's password and creates its pool. Nothing connects yet. */
    public static ConnectionRegistry open(ServerConfig config, SecretResolver secrets)
            throws ConfigException {
        List<ProfileRuntime> runtimes = new ArrayList<>();
        Map<String, String> fingerprints = new LinkedHashMap<>();
        try {
            for (ConnectionProfile profile : config.connections().values()) {
                String password = secrets.resolve(profile.password(), "connections." + profile.name() + ".password");
                runtimes.add(create(profile, password));
                fingerprints.put(profile.name(), fingerprint(password));
            }
        } catch (ConfigException e) {
            runtimes.forEach(ProfileRuntime::close);
            throw e;
        }
        ConnectionRegistry registry = new ConnectionRegistry(runtimes);
        registry.fingerprints = fingerprints;
        return registry;
    }

    /**
     * What {@link #update} did.
     *
     * @param added profiles that are new or replaced; they have not connected yet
     * @param removed names of profiles that are gone
     * @param failed profiles that could not be loaded, with the reason (no secrets in it)
     */
    public record Update(List<ProfileRuntime> added, List<String> removed, Map<String, String> failed) {

        public boolean changed() {
            return !added.isEmpty() || !removed.isEmpty();
        }
    }

    /**
     * Makes the registry match {@code config}. A profile keeps its pool when its settings and
     * password are unchanged. A profile whose password cannot be read is left out, and reported.
     */
    public synchronized Update update(ServerConfig config, SecretResolver secrets) {
        Map<String, ProfileRuntime> current = profiles;
        Map<String, ProfileRuntime> next = new LinkedHashMap<>();
        Map<String, String> nextFingerprints = new LinkedHashMap<>();
        List<ProfileRuntime> added = new ArrayList<>();
        Map<String, String> failed = new LinkedHashMap<>();
        for (ConnectionProfile profile : config.connections().values()) {
            String name = profile.name();
            ProfileRuntime old = current.get(name);
            boolean same = old != null && old.profile().equals(profile);
            if (same && !(profile.password() instanceof SecretRef.File) && fingerprints.containsKey(name)) {
                // Environment variables cannot change under a running process, and commands are not
                // run again for an unchanged profile (they may ask the user for permission).
                next.put(name, old);
                nextFingerprints.put(name, fingerprints.get(name));
                continue;
            }
            String password;
            try {
                password = secrets.resolve(profile.password(), "connections." + name + ".password");
            } catch (ConfigException e) {
                failed.put(name, e.getMessage());
                LOG.warn("Connection '{}' was not loaded: {}", name, e.getMessage());
                continue;
            }
            String fingerprint = fingerprint(password);
            if (same && fingerprint.equals(fingerprints.get(name))) {
                next.put(name, old);
            } else {
                ProfileRuntime runtime = create(profile, password);
                next.put(name, runtime);
                added.add(runtime);
            }
            nextFingerprints.put(name, fingerprint);
        }
        List<ProfileRuntime> retired = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        for (ProfileRuntime old : current.values()) {
            if (next.get(old.name()) != old) {
                retired.add(old);
                if (!next.containsKey(old.name())) {
                    removed.add(old.name());
                }
            }
        }
        profiles = Collections.unmodifiableMap(next);
        fingerprints = nextFingerprints;
        if (!retired.isEmpty()) {
            RETIRE.schedule(() -> retired.forEach(ProfileRuntime::close), RETIRE_AFTER.toSeconds(), TimeUnit.SECONDS);
        }
        return new Update(List.copyOf(added), List.copyOf(removed), Collections.unmodifiableMap(failed));
    }

    private static ProfileRuntime create(ConnectionProfile profile, String password) {
        return ProfileRuntime.open(profile, password);
    }

    private static String fingerprint(String password) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((password == null ? "\0null" : password).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The connections with edits in the config file that wait for the user, new ones included. */
    public void onHold(Set<String> names) {
        onHold = Set.copyOf(names);
    }

    public boolean isOnHold(String name) {
        return onHold.contains(name);
    }

    public ProfileRuntime get(String name) throws ConnectionUnavailableException {
        Map<String, ProfileRuntime> current = profiles;
        ProfileRuntime runtime = name == null ? null : current.get(name);
        if (runtime == null && name != null && isOnHold(name)) {
            throw new ConnectionUnavailableException("Connection '" + name + "' is in the config file but on hold: it "
                    + "was added outside the setup page. Ask the user to open the setup page (open_setup) and choose "
                    + "\"Keep them\". Restarting or editing the file again does not help.");
        }
        if (runtime == null) {
            throw new ConnectionUnavailableException(current.isEmpty()
                    ? "There are no connections yet. Call open_setup so the user can add one."
                    : "Unknown connection '" + name + "'. Available connections: " + String.join(", ", current.keySet())
                            + ".");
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
    public List<ProfileRuntime> probeAll(Duration timeout, boolean includeTunnels) {
        return probe(includeTunnels ? profiles.values()
                : profiles.values().stream().filter(r -> !r.profile().hasTunnel()).toList(), timeout);
    }

    /**
     * Probes {@code runtimes} like {@link #probeAll}, leaving out those with a tunnel: a tunnel starts
     * on first use, not because an editor opened.
     */
    public static List<ProfileRuntime> probeWithoutTunnels(Collection<ProfileRuntime> runtimes, Duration timeout) {
        return probe(runtimes.stream().filter(r -> !r.profile().hasTunnel()).toList(), timeout);
    }

    private static List<ProfileRuntime> probe(Collection<ProfileRuntime> runtimes, Duration timeout) {
        Map<ProfileRuntime, CompletableFuture<Void>> futures = new LinkedHashMap<>();
        for (ProfileRuntime runtime : runtimes) {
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
                LOG.info("Connection '{}': {} ({})", runtime.name(), runtime.serverVersion(),
                        runtime.profile().access());
            } catch (TimeoutException e) {
                LOG.warn("Connection '{}': no answer within {} s; it will be checked on first use.",
                        runtime.name(), timeout.toSeconds());
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null && e.getCause().getCause() != null
                        ? e.getCause().getCause() : e.getCause();
                if (cause instanceof SQLException sql && sql.getCause() instanceof ConnectionUnavailableException u) {
                    LOG.warn("{} It will be tried again on first use.", u.getMessage());
                } else {
                    LOG.warn("Connection '{}': could not connect ({}); it will be checked on first use.",
                            runtime.name(), ErrorMessages.connectionProblem(cause, runtime.profile()));
                }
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
