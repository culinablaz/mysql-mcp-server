package io.github.culinablaz.safersqlmcp.mcp;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import io.github.culinablaz.safersqlmcp.approval.ApprovalCard;
import io.github.culinablaz.safersqlmcp.approval.CardEditors;

/**
 * Leaves every trace of the {@link ApprovalCard} out of what the client is told, unless it is one of the
 * {@link CardEditors}: the card's tool, the mark on the tools that show the card, and the resources that hold it. The
 * tools are registered before the client says who it is, and the SDK has no hook to list them per client, hence the
 * streams. The client counts as another editor until its {@code initialize} says otherwise.
 */
final class CardForClient {

    private static final Logger LOG = LoggerFactory.getLogger(CardForClient.class);
    private static final int MAX_LINE = 1 << 20;
    private static final byte[] INITIALIZE = "\"initialize\"".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TOOLS = "\"tools\"".getBytes(StandardCharsets.UTF_8);

    private volatile boolean shown;

    /** Passes the client's messages on unchanged and reads who it is. */
    InputStream watch(InputStream in) {
        return new FilterInputStream(in) {
            private final ByteArrayOutputStream line = new ByteArrayOutputStream();
            private boolean known;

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
                for (int i = 0; i < n && !known; i++) {
                    feed(buf[off + i]);
                }
                return n;
            }

            private void feed(byte b) {
                if (known) {
                    return;
                }
                if (b != '\n') {
                    if (line.size() < MAX_LINE) {
                        line.write(b);
                    }
                    return;
                }
                byte[] message = line.toByteArray();
                line.reset();
                if (CancelWatch.contains(message, INITIALIZE)) {
                    known = initialize(message);
                }
            }
        };
    }

    private boolean initialize(byte[] message) {
        try {
            JsonNode node = JsonMapper.shared().readTree(message);
            if (!node.path("method").asString("").equals("initialize")) {
                return false;
            }
            JsonNode client = node.path("params").path("clientInfo");
            shown = CardEditors.include(client.path("name").asString(null), client.path("version").asString(null),
                    node.path("params").path("capabilities").path("extensions").has(ApprovalCard.EXTENSION));
            return true;
        } catch (RuntimeException e) {
            LOG.debug("Could not read a client message: {}", e.toString());
            return false;
        }
    }

    /** Passes the server's messages on, without the card where the client does not get it. */
    OutputStream filter(OutputStream out) {
        return new FilterOutputStream(out) {
            private final ByteArrayOutputStream line = new ByteArrayOutputStream();

            @Override
            public synchronized void write(int b) throws IOException {
                line.write(b);
                if (b == '\n') {
                    byte[] message = line.toByteArray();
                    line.reset();
                    out.write(shown || !CancelWatch.contains(message, TOOLS) ? message : withoutCard(message));
                }
            }

            @Override
            public synchronized void write(byte[] buf, int off, int len) throws IOException {
                for (int i = off; i < off + len; i++) {
                    write(buf[i]);
                }
            }
        };
    }

    private static byte[] withoutCard(byte[] message) {
        JsonNode node = JsonMapper.shared().readTree(message);
        if (node.path("result").path("tools") instanceof ArrayNode tools) {
            for (int i = tools.size() - 1; i >= 0; i--) {
                if (tools.get(i).path("name").asString("").equals(ApprovalCard.TOOL)) {
                    tools.remove(i);
                } else if (tools.get(i) instanceof ObjectNode tool) {
                    tool.remove("_meta"); // Only the card's mark is ever there.
                }
            }
        } else if (node.path("result").path("capabilities") instanceof ObjectNode capabilities) {
            capabilities.remove("resources");
        } else {
            return message;
        }
        return (JsonMapper.shared().writeValueAsString(node) + "\n").getBytes(StandardCharsets.UTF_8);
    }
}
