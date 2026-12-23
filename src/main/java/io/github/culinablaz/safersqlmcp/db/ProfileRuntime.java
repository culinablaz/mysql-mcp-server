package io.github.culinablaz.safersqlmcp.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.config.TunnelCommand;
import io.github.culinablaz.safersqlmcp.dialect.DialectDriver;
import io.github.culinablaz.safersqlmcp.dialect.Dialects;
import io.github.culinablaz.safersqlmcp.dialect.GrantReport;
import io.github.culinablaz.safersqlmcp.dialect.ServerDialect;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;

/**
 * A connection profile at runtime: its driver, pool and SQL policy, and the result of the startup
 * probe (which server answered, and the grant check).
 */
public final class ProfileRuntime implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ProfileRuntime.class);

    /** Outcome of the grant check. */
    public enum GrantState {
        /** Not checked yet (the database was unreachable, or no call has been made). */
        UNCHECKED,
        /** Checked; read-only profiles have no write privileges, or only a warning was logged. */
        VERIFIED,
        /** A read-only profile with {@code requireReadOnlyGrants} whose account can write. */
        BLOCKED
    }

    /** How long a tunnel stays up without queries. */
    static final Duration TUNNEL_IDLE = Duration.ofMinutes(15);
    private static final Duration TUNNEL_START = Duration.ofSeconds(30);
    private static final ScheduledExecutorService IDLE_CHECKS = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tunnel-idle");
        t.setDaemon(true);
        return t;
    });

    private final ConnectionProfile profile;
    private final DialectDriver driver;
    private final HikariDataSource dataSource;
    private final SqlPolicy policy;
    private final Tunnel tunnel;
    private final Duration tunnelIdle;
    private final ScheduledFuture<?> idleCheck;
    private volatile long lastUse = System.nanoTime();
    private volatile ServerDialect dialect;
    private volatile GrantState grantState = GrantState.UNCHECKED;
    private volatile String blockedReason;
    /** How long the list of stored functions is used before it is read again. */
    private static final Duration FUNCTIONS_FRESH = Duration.ofSeconds(30);

    private record FunctionNames(Set<String> names, long readAt) {
    }

    private volatile FunctionNames functions;

    public ProfileRuntime(ConnectionProfile profile, HikariDataSource dataSource, SqlPolicy policy) {
        this(profile, dataSource, policy, null, TUNNEL_IDLE);
    }

    ProfileRuntime(ConnectionProfile profile, HikariDataSource dataSource, SqlPolicy policy, Tunnel tunnel,
            Duration tunnelIdle) {
        this.profile = profile;
        this.driver = Dialects.of(profile);
        this.dataSource = dataSource;
        this.policy = policy;
        this.tunnel = tunnel;
        this.tunnelIdle = tunnelIdle;
        if (policy != null) {
            policy.storedFunctions(this::storedFunctions);
            policy.actingFunctions(this::actingFunctions);
        }
        long every = Math.max(1, Math.min(30, tunnelIdle.toSeconds() / 2));
        this.idleCheck = tunnel == null ? null
                : IDLE_CHECKS.scheduleWithFixedDelay(this::stopIdleTunnel, every, every, TimeUnit.SECONDS);
    }

    /** The pool, policy and (for a tunnel profile) tunnel for {@code profile}. Nothing connects yet. */
    public static ProfileRuntime open(ConnectionProfile profile, String password) {
        return open(profile, password, TUNNEL_IDLE);
    }

    /** {@link #open(ConnectionProfile, String)} with another idle time, for tests. */
    public static ProfileRuntime open(ConnectionProfile profile, String password, Duration tunnelIdle) {
        SqlPolicy policy = Dialects.of(profile).policy(profile);
        if (!profile.hasTunnel()) {
            return new ProfileRuntime(profile, DataSourceFactory.create(profile, password), policy);
        }
        Tunnel tunnel = new Tunnel(profile.name(), TunnelCommand.parse(profile.tunnel()), Tunnel.freePort(),
                TUNNEL_START);
        return new ProfileRuntime(profile, DataSourceFactory.create(profile, password, tunnel.port()), policy, tunnel,
                tunnelIdle);
    }

    /** The tunnel, or {@code null} when the profile connects directly. */
    public Tunnel tunnel() {
        return tunnel;
    }

    /** Starts the tunnel if the profile has one and it is not running. */
    private void tunnelUp() throws ConnectionUnavailableException {
        lastUse = System.nanoTime();
        if (tunnel == null) {
            return;
        }
        try {
            tunnel.ensureUp();
        } catch (Tunnel.TunnelException e) {
            throw new ConnectionUnavailableException("The tunnel for connection '" + profile.name() + "' did not "
                    + "start: " + e.getMessage() + ". The user can see its output with Test on the setup page "
                    + "(open_setup).");
        }
        lastUse = System.nanoTime();
    }

    /** Stops a tunnel nobody has used for a while; the next call starts it again. */
    private void stopIdleTunnel() {
        try {
            if (tunnel == null || !tunnel.running()
                    || System.nanoTime() - lastUse < tunnelIdle.toNanos()
                    || dataSource.getHikariPoolMXBean() == null
                    || dataSource.getHikariPoolMXBean().getActiveConnections() > 0) {
                return;
            }
            synchronized (tunnel) {
                if (System.nanoTime() - lastUse < tunnelIdle.toNanos()) {
                    return;
                }
                // Close idle pooled connections first: they would break once the tunnel is gone.
                dataSource.getHikariPoolMXBean().softEvictConnections();
                tunnel.stop();
            }
        } catch (RuntimeException e) {
            LOG.debug("Idle check for connection '{}' failed", profile.name(), e);
        }
    }

    public ConnectionProfile profile() {
        return profile;
    }

    public SqlPolicy policy() {
        return policy;
    }

    public String name() {
        return profile.name();
    }

    /** Server version from the last successful probe, or {@code null}. */
    public String serverVersion() {
        ServerDialect d = dialect;
        return d == null ? null : d.identity().versionText();
    }

    /** The profile's database driver. */
    public DialectDriver driver() {
        return driver;
    }

    public GrantState grantState() {
        return grantState;
    }

    /**
     * The driver bound to the server that answered, with its version's quirks. Probes the server first if no
     * connection has been made yet.
     */
    public ServerDialect dialect() throws SQLException {
        if (dialect == null) {
            probe();
        }
        return dialect;
    }

    /**
     * Takes a connection from the pool. The first call for a profile that has not been verified
     * runs the probe first, so a read-only profile is never used before its grants are checked.
     */
    public Connection borrow() throws SQLException, ConnectionUnavailableException {
        if (grantState == GrantState.UNCHECKED) {
            probe();
        }
        if (grantState == GrantState.BLOCKED) {
            throw new ConnectionUnavailableException(blockedReason);
        }
        tunnelUp();
        return dataSource.getConnection();
    }

    /**
     * Connects, reads the server version and checks the grants: a read-only profile whose account can write gets
     * a warning (or is refused with {@code requireReadOnlyGrants}), and risky privileges are logged for every
     * profile. Safe
     * to call more than once.
     *
     * @throws SQLException when the database cannot be reached
     */
    public synchronized void probe() throws SQLException {
        if (grantState != GrantState.UNCHECKED) {
            return;
        }
        if (tunnel != null) {
            try {
                tunnelUp();
            } catch (ConnectionUnavailableException e) {
                throw new SQLException(e.getMessage(), "08001", e);
            }
        }
        // Connect directly rather than through the pool: the pool retries a refused login until
        // its timeout, while a direct connection reports "access denied" at once.
        try (Connection c = directConnection()) {
            ServerDialect attached = driver.attach(driver.identify(c));
            dialect = attached;
            GrantReport report;
            try {
                report = attached.grants(c);
            } catch (SQLException e) {
                if (profile.access() == AccessLevel.READ_ONLY) {
                    throw e;
                }
                // A connection that may write is not refused for its grants, so it need not be refused here either.
                LOG.warn("Could not read the grants of connection '{}': {}", profile.name(), e.getMessage());
                grantState = GrantState.VERIFIED;
                return;
            }
            applyGrantReport(report);
        }
    }

    private void applyGrantReport(GrantReport report) {
        if (report.risky()) {
            LOG.warn("Connection '{}' uses a database account with {}. An agent's account should not need them: they "
                    + "reach the server's files, other sessions, stored routines or other accounts. Use an account "
                    + "with only the privileges its access level needs.", profile.name(),
                    String.join(", ", report.riskyPrivileges()));
        }
        if (profile.access() != AccessLevel.READ_ONLY) {
            grantState = GrantState.VERIFIED;
            return;
        }
        Set<String> extra = new TreeSet<>(report.extraPrivileges());
        extra.removeAll(report.riskyPrivileges());
        if (!extra.isEmpty()) {
            LOG.warn("Connection '{}' is read-only, but its database account also has {}. A read-only account only "
                    + "needs SELECT (and SHOW VIEW).", profile.name(), String.join(", ", extra));
        }
        if (report.canWrite()) {
            String privileges = String.join(", ", report.writePrivileges());
            if (profile.requireReadOnlyGrants()) {
                blockedReason = "Connection '" + profile.name() + "' is disabled: it is read-only, but its database "
                        + "account can write (" + privileges + "). Read-only connections need an account that can "
                        + "only read (requireReadOnlyGrants). The user can fix this on the setup page (open_setup): use "
                        + "such an account, or switch off \"Refuse this connection if its account can write\".";
                grantState = GrantState.BLOCKED;
                LOG.error(blockedReason);
                return;
            }
            LOG.warn("Connection '{}' is read-only, but its database account can write ({}). The server still blocks "
                    + "writes, but the grants are the real boundary: use an account with SELECT only, or set "
                    + "requireReadOnlyGrants: true to refuse this profile.", profile.name(), privileges);
        }
        grantState = GrantState.VERIFIED;
    }

    /** Reason the profile is disabled, or {@code null}. */
    public String blockedReason() {
        return blockedReason;
    }

    private Connection directConnection() throws SQLException {
        Properties props = new Properties();
        props.putAll(dataSource.getDataSourceProperties());
        props.setProperty("user", dataSource.getUsername());
        if (dataSource.getPassword() != null) {
            props.setProperty("password", dataSource.getPassword());
        }
        return driver.connect(dataSource.getJdbcUrl(), props);
    }

    /**
     * The stored functions a bare call can reach, for the policy. Read from the server and kept for
     * {@link #FUNCTIONS_FRESH}, so one created meanwhile is noticed soon. The policy asks for a profile that limits
     * what can be read, and for a database whose functions can act outside their transaction.
     */
    private Set<String> storedFunctions() throws SqlRejectedException {
        FunctionNames known = functions;
        if (known != null && System.nanoTime() - known.readAt() < FUNCTIONS_FRESH.toNanos()) {
            return known.names();
        }
        try (Connection c = borrow()) {
            ServerDialect server = dialect();
            server.resetSession(c, profile.limits(), true, policy == null ? null : policy.defaultSchema());
            Set<String> names = server.storedFunctions(c);
            functions = new FunctionNames(names, System.nanoTime());
            return names;
        } catch (ConnectionUnavailableException e) {
            throw new SqlRejectedException(e.getMessage());
        } catch (SQLException e) {
            throw new SqlRejectedException("The statement calls functions, and the stored functions of connection '"
                    + profile.name() + "' could not be read to check them: " + ErrorMessages.describe(e, profile));
        }
    }

    /** The policy's {@link io.github.culinablaz.safersqlmcp.sql.ActingFunctions}: most statements only need the names. */
    private Set<String> actingFunctions(Set<String> calls, Set<String> names) throws SqlRejectedException {
        Set<String> stored = storedFunctions();
        Set<String> called = calls.stream().filter(stored::contains).collect(Collectors.toSet());
        Set<String> attributes = names.stream().filter(n -> stored.contains(n) && !called.contains(n))
                .collect(Collectors.toSet());
        if (called.isEmpty() && attributes.isEmpty()) {
            return Set.of();
        }
        try (Connection c = borrow()) {
            ServerDialect server = dialect();
            server.resetSession(c, profile.limits(), true, policy.defaultSchema());
            return server.actingFunctions(c, called, attributes);
        } catch (ConnectionUnavailableException e) {
            throw new SqlRejectedException(e.getMessage());
        } catch (SQLException e) {
            throw new SqlRejectedException("The statement uses functions of connection '" + profile.name()
                    + "' that could not be read to check them: " + ErrorMessages.describe(e, profile));
        }
    }

    /** Removes a connection whose state is uncertain (for example, a failed ROLLBACK) from the pool. */
    public void evict(Connection connection) {
        dataSource.evictConnection(connection);
    }

    @Override
    public void close() {
        if (idleCheck != null) {
            idleCheck.cancel(false);
        }
        dataSource.close();
        if (tunnel != null) {
            tunnel.close();
        }
    }
}
