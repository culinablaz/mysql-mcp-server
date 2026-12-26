package io.github.culinablaz.safersqlmcp.mcp;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * Passes the server's messages on, and leaves one tool out of every {@code tools/list} answer. The tool still
 * works for a caller that knows it.
 *
 * <p>The approval card's tool must stay out of the agent's reach. Marking it {@code visibility: ["app"]} asks the
 * editor for that, and some editors ignore the mark; an agent offered the tool can approve its own changes. Not
 * listing it does not depend on them. An editor that refuses the card a tool it was not told about shows no
 * question, and the setup window asks instead. The SDK has no hook for this, hence the stream.
 */
final class UnlistedTool extends FilterOutputStream {

    private final String tool;
    private final byte[] marker;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();

    UnlistedTool(OutputStream out, String tool) {
        super(out);
        this.tool = tool;
        this.marker = ("\"" + tool + "\"").getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public synchronized void write(int b) throws IOException {
        line.write(b);
        if (b == '\n') {
            byte[] message = line.toByteArray();
            line.reset();
            out.write(CancelWatch.contains(message, marker) ? without(message) : message);
        }
    }

    @Override
    public synchronized void write(byte[] buf, int off, int len) throws IOException {
        for (int i = off; i < off + len; i++) {
            write(buf[i]);
        }
    }

    private byte[] without(byte[] message) {
        JsonNode node = JsonMapper.shared().readTree(message);
        if (!(node.path("result").path("tools") instanceof ArrayNode tools)) {
            return message;
        }
        for (int i = tools.size() - 1; i >= 0; i--) {
            if (tool.equals(tools.get(i).path("name").asString(""))) {
                tools.remove(i);
            }
        }
        return (JsonMapper.shared().writeValueAsString(node) + "\n").getBytes(StandardCharsets.UTF_8);
    }
}
