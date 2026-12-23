package io.github.culinablaz.safersqlmcp.mcp;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Passes the client's messages to the SDK unchanged, and notices when the client cancels a call to
 * one of {@code tools} ({@code notifications/cancelled}, sent when the user interrupts the agent or
 * the call times out). The SDK does not hand cancellations to tools, and a change that waits for
 * the user's approval must not run once nobody waits for its result.
 *
 * <p>Calls are matched by their progress token, which the tool also sees; a call without one is
 * reported as {@code null}.
 */
public final class CancelWatch extends FilterInputStream {

    private static final Logger LOG = LoggerFactory.getLogger(CancelWatch.class);
    private static final int MAX_LINE = 1 << 20;
    private static final int REMEMBERED = 64;
    private static final byte[] CALL = "tools/call".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CANCELLED = "notifications/cancelled".getBytes(StandardCharsets.UTF_8);

    private final Set<String> tools;
    private final Consumer<String> onCancel;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private boolean lineTooLong;
    /** Request id (as JSON text) of recent calls to {@code tools}, to their progress token ("" for none). */
    private final Map<String, String> calls = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > REMEMBERED;
        }
    };

    /**
     * @param tools names of the tools whose cancellation matters
     * @param onCancel receives the cancelled call's progress token as text, or {@code null}
     */
    public CancelWatch(InputStream in, Set<String> tools, Consumer<String> onCancel) {
        super(in);
        this.tools = Set.copyOf(tools);
        this.onCancel = onCancel;
    }

    @Override
    public int read() throws IOException {
        int b = super.read();
        if (b >= 0) {
            feed((byte) b);
        }
        return b;
    }

    @Override
    public int read(byte[] buf, int off, int len) throws IOException {
        int n = super.read(buf, off, len);
        for (int i = 0; i < n; i++) {
            feed(buf[off + i]);
        }
        return n;
    }

    private void feed(byte b) {
        if (b == '\n') {
            if (!lineTooLong) {
                inspect(line.toByteArray());
            }
            line.reset();
            lineTooLong = false;
        } else if (line.size() < MAX_LINE) {
            line.write(b);
        } else {
            lineTooLong = true;
        }
    }

    private void inspect(byte[] message) {
        boolean call = contains(message, CALL);
        boolean cancelled = !call && contains(message, CANCELLED);
        if (!call && !cancelled) {
            return;
        }
        try {
            JsonNode node = JsonMapper.shared().readTree(message);
            String method = node.path("method").asString("");
            if (call && method.equals("tools/call") && node.has("id")
                    && tools.contains(node.path("params").path("name").asString(""))) {
                JsonNode token = node.path("params").path("_meta").path("progressToken");
                calls.put(node.get("id").toString(), token.isMissingNode() || token.isNull() ? "" : token.asString());
            } else if (cancelled && method.equals("notifications/cancelled")) {
                String token = calls.remove(node.path("params").path("requestId").toString());
                if (token != null) {
                    onCancel.accept(token.isEmpty() ? null : token);
                }
            }
        } catch (RuntimeException e) {
            // Not ours to judge: the SDK reports malformed messages.
            LOG.debug("Could not read a client message: {}", e.toString());
        }
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
