package io.github.culinablaz.safersqlmcp.ui;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.approval.ApprovalCard;
import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.safersqlmcp.approval.PrivacyReview;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.SecretResolver;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetup;

/**
 * The setup page inside a running MCP server. It starts when the agent first asks for it, on a
 * random loopback port, and stops when its window is closed (or after a while if no window opens).
 * What still waits for the user then ends unanswered, since nobody can see it any more. Every time
 * it is opened the browser gets a fresh one-time link; the link never goes to the agent or the log,
 * so the agent cannot sign in to the page and approve its own proposals.
 */
public final class SetupService implements SetupHost, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SetupService.class);
    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(30);
    private static final Duration REOPEN_AFTER = Duration.ofSeconds(5);
    private static final Duration PROGRESS_EVERY = Duration.ofSeconds(10);
    static final String NO_BROWSER = "Could not open a browser on this computer. Ask the user to run the server "
            + "with `safer-sql-mcp setup` in a terminal to change connections.";

    private final Path configFile;
    private final SecretResolver resolver;
    private final Browser browser;
    private final Duration answerWait;
    private final Duration changeWait;
    private final Proposals proposals = new Proposals();
    private final ChangeApprovals changes = new ChangeApprovals();
    /** Progress tokens of recent calls the client stopped waiting for. */
    private final Set<String> withdrawn = Collections.newSetFromMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 64;
        }
    });
    private volatile Supplier<Map<String, String>> listener = Map::of;
    private volatile boolean proposalsEnabled;
    private volatile boolean approvesInEditor;
    private final ApprovalCard card = new ApprovalCard();
    private volatile boolean cardOffered;
    private volatile boolean approvesInChat;
    private UiServer server;
    private long lastOpenNanos;

    /**
     * @param answerWait how long {@link #propose} waits for the user before it returns "pending"
     */
    public SetupService(Path configFile, SecretResolver resolver, Browser browser, Duration answerWait) {
        this(configFile, resolver, browser, answerWait, CHANGE_WAIT);
    }

    /**
     * @param answerWait how long {@link #propose} waits for the user before it returns "pending"
     * @param changeWait how long {@link #confirmChange} waits before the change expires unanswered
     */
    public SetupService(Path configFile, SecretResolver resolver, Browser browser, Duration answerWait,
            Duration changeWait) {
        this.configFile = configFile;
        this.resolver = resolver;
        this.browser = browser;
        this.answerWait = answerWait;
        this.changeWait = changeWait;
    }

    /**
     * Called after the page saves the config, before the save is answered; returns connections the
     * server could not load, with the reason.
     */
    public void onSaved(Supplier<Map<String, String>> listener) {
        this.listener = listener;
    }

    /** Follows {@code setup.agentProposals} in the current config. */
    public void proposalsEnabled(boolean enabled) {
        this.proposalsEnabled = enabled;
    }

    @Override
    public boolean proposalsEnabled() {
        return proposalsEnabled;
    }

    /** Follows {@code setup.approveIn} in the current config, as the config guard let it through. */
    public void approvesInEditor(boolean inEditor) {
        this.approvesInEditor = inEditor;
    }

    /**
     * Follows {@code setup.approveIn: chat}. It cannot come on while the server runs: the client reads the card,
     * and that there is one, when it connects.
     */
    public void approvesInChat(boolean inChat, boolean starting) {
        if (starting) {
            cardOffered = inChat;
        } else if (inChat && !cardOffered) {
            LOG.info("setup.approveIn: chat applies once the editor restarts this server; until then the window asks.");
        }
        approvesInChat = inChat && cardOffered;
    }

    @Override
    public ApprovalCard card() {
        return approvesInChat ? card : null;
    }

    @Override
    public boolean approvesInEditor() {
        return approvesInEditor;
    }

    /** Whether the page was opened in the last few seconds; otherwise records that it is opened now. */
    private synchronized boolean openedJustNow() {
        long now = System.nanoTime();
        if (lastOpenNanos != 0 && now - lastOpenNanos < REOPEN_AFTER.toNanos()) {
            return true;
        }
        lastOpenNanos = now;
        return false;
    }

    /** Nothing was opened after all, so the next attempt need not wait. */
    private synchronized void forgetOpen() {
        lastOpenNanos = 0;
    }

    private synchronized void markOpened() {
        lastOpenNanos = System.nanoTime();
    }

    @Override
    public String open() throws UnavailableException {
        if (openedJustNow()) {
            return "The setup page was opened a moment ago; ask the user to look at their browser.";
        }
        if (!browser.open(launchUrl(null))) {
            forgetOpen();
            throw new UnavailableException(NO_BROWSER);
        }
        return "Opened the setup page in the user's browser. What they save there applies here without a restart; "
                + "call list_connections when they are done.";
    }

    @Override
    public Answer propose(Proposal proposal, Consumer<String> progress)
            throws InvalidArgumentException, UnavailableException {
        if (!proposalsEnabled) {
            throw new UnavailableException("Proposals are turned off. Call open_setup instead.");
        }
        Proposals.Pending open = proposals.current();
        if (open != null && open.created().plus(REOPEN_AFTER).isAfter(Instant.now())) {
            // Each proposal opens a tab; do not let a looping agent open one after another.
            throw new UnavailableException("A proposal was opened a moment ago and is waiting for the user. Wait for "
                    + "the answer before proposing again.");
        }
        Proposals.Pending pending;
        try {
            pending = api().propose(proposal.name(), proposal.reason(), proposal.fields());
        } catch (ApiException e) {
            throw new InvalidArgumentException(e.getMessage());
        }
        if (!browser.open(launchUrl("proposal=" + pending.id()))) {
            proposals.finish(pending.id(), Proposals.Decision.of(Proposals.Decision.Status.EXPIRED));
            throw new UnavailableException(NO_BROWSER);
        }
        // Agents tend to call open_setup alongside; that must not open a second, empty window.
        markOpened();
        LOG.info("The agent proposed {} connection '{}'; waiting for the user in the setup page.",
                pending.edit() ? "changes to" : "a new", pending.name());
        long deadline = System.nanoTime() + answerWait.toNanos();
        progress.accept("Waiting for the user to review the connection in their browser");
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return new Answer(Answer.Status.PENDING, null, "No answer yet. The proposal stays open in the user's browser for "
                        + "up to " + Proposals.LIFETIME.toMinutes() + " minutes; call list_connections later to see "
                        + "whether '" + pending.name() + "' was added.");
            }
            try {
                Proposals.Decision d = pending.decision()
                        .get(Math.min(left, PROGRESS_EVERY.toNanos()), TimeUnit.NANOSECONDS);
                return answer(pending, d);
            } catch (TimeoutException e) {
                progress.accept("Still waiting for the user");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Answer(Answer.Status.PENDING, null, "Stopped waiting; the proposal is still open in the browser.");
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            }
        }
    }

    @Override
    public Approval confirmChange(Change change, Consumer<String> progress) throws UnavailableException {
        ChangeApprovals.Pending pending = changes.add(change, Instant.now().plus(changeWait));
        if (pending == null) {
            return new Approval(ChangeStatus.BUSY, null);
        }
        if (!browser.open(launchUrl("change=" + pending.id()))) {
            changes.finish(pending.id(), ChangeApprovals.Decision.of(ChangeStatus.WITHDRAWN));
            throw new UnavailableException(NO_BROWSER);
        }
        markOpened();
        LOG.info("A {} on connection '{}' is waiting for the user's approval in the setup page.",
                change.statementType(), change.connection());
        long deadline = System.nanoTime() + changeWait.toNanos();
        progress.accept("Waiting for the user to approve the change in their browser");
        while (true) {
            long left = deadline - System.nanoTime();
            try {
                ChangeApprovals.Decision d = left <= 0 ? null
                        : pending.decision().get(Math.min(left, PROGRESS_EVERY.toNanos()), TimeUnit.NANOSECONDS);
                if (d == null) {
                    // Out of time; if the user answered at the last moment, their answer counts.
                    changes.finish(pending.id(), ChangeApprovals.Decision.of(ChangeStatus.EXPIRED));
                    d = pending.decision().join();
                }
                LOG.info("The user's answer to the {} on connection '{}': {}", change.statementType(),
                        change.connection(), d.status());
                return new Approval(d.status().asToldToAgent(), d.note());
            } catch (TimeoutException e) {
                progress.accept("Still waiting for the user to approve the change");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                changes.finish(pending.id(), ChangeApprovals.Decision.of(ChangeStatus.WITHDRAWN));
                return new Approval(ChangeStatus.EXPIRED, null);
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            }
        }
    }

    @Override
    public void changeRan(Change change, boolean ok, String message) {
        changes.ran(change, new ChangeApprovals.Outcome(ok, message));
    }

    @Override
    public void withdrawChange(String callKey) {
        if (callKey != null) {
            synchronized (withdrawn) {
                withdrawn.add(callKey);
            }
        }
        ChangeApprovals.Pending p = changes.waiting();
        if (p != null && Objects.equals(p.change().callKey(), callKey)) {
            LOG.info("The agent stopped waiting for the {} on connection '{}'; it will not run.",
                    p.change().statementType(), p.change().connection());
        }
        changes.withdraw(callKey);
        card.withdraw(callKey);
    }

    @Override
    public boolean withdrawn(String callKey) {
        synchronized (withdrawn) {
            return callKey != null && withdrawn.contains(callKey);
        }
    }

    static Answer answer(Proposals.Pending pending, Proposals.Decision d) {
        return switch (d.status()) {
            case APPROVED -> {
                String text = "The user approved and saved connection '" + d.connection() + "' (access: " + d.access()
                        + ").";
                if (d.problem() != null) {
                    yield new Answer(Answer.Status.APPROVED, d.connection(), text + " The server could not load it, though: "
                            + d.problem() + ". The user can fix that in the setup page.");
                }
                if (pending.edit()) {
                    yield new Answer(Answer.Status.APPROVED, d.connection(), text + " It is ready to use.");
                }
                // A new connection masks nothing yet: what to mask comes from a look at its schema.
                yield new Answer(Answer.Status.APPROVED, d.connection(), text + " It is ready to use. Nothing is masked on it "
                        + "yet.\n\nNext, ask the user "
                        + "whether you should review it for columns and tables that hold secrets or personal data, from "
                        + "names and types only (no rows), and propose masks. If they agree:\n"
                        + PrivacyReview.steps(d.connection()));
            }
            case REJECTED -> new Answer(Answer.Status.REJECTED, null, "The user rejected the proposal for '" + pending.name()
                    + "'. Do not propose it again unless they ask.");
            case REPLACED -> new Answer(Answer.Status.REJECTED, null, "A newer proposal replaced this one.");
            case EXPIRED -> new Answer(Answer.Status.REJECTED, null, "The proposal expired without an answer.");
        };
    }

    /** A fresh one-time link to the page, starting the page if it is not running. */
    private String launchUrl(String extra) {
        return server().newLaunchUrl(extra);
    }

    private synchronized UiServer server() {
        if (server == null || server.isClosed()) {
            ClientSetup client = ClientSetup.detect(configFile);
            UiApi api = new UiApi(ConfigDocument.load(configFile), resolver, client, proposals, changes, () -> listener.get(), true);
            try {
                server = UiServer.start(api, 0, IDLE_TIMEOUT, this::pageStopped);
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot start the setup page", e);
            }
            LOG.info("Setup page started on 127.0.0.1:{}", server.port());
        }
        return server;
    }

    /** The page stopped: a change or proposal still waiting has nobody to answer it. */
    private void pageStopped() {
        ChangeApprovals.Pending waiting = changes.waiting();
        if (waiting != null && changes.finish(waiting.id(), ChangeApprovals.Decision.of(ChangeStatus.DISMISSED))) {
            LOG.info("The setup window was closed before the {} on connection '{}' was answered; it will not run.",
                    waiting.change().statementType(), waiting.change().connection());
        }
        Proposals.Pending open = proposals.current();
        if (open != null) {
            proposals.finish(open.id(), Proposals.Decision.of(Proposals.Decision.Status.EXPIRED));
        }
    }

    private synchronized UiApi api() {
        server();
        return server.api();
    }

    @Override
    public synchronized void close() {
        ChangeApprovals.Pending waiting = changes.waiting();
        if (waiting != null) {
            changes.finish(waiting.id(), ChangeApprovals.Decision.of(ChangeStatus.WITHDRAWN));
        }
        if (server != null) {
            server.close();
        }
    }
}
