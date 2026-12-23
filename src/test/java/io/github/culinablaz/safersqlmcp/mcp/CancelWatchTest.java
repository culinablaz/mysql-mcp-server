package io.github.culinablaz.safersqlmcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** Cancellations of write calls reach the setup service; every byte still reaches the SDK. */
class CancelWatchTest {

    private final List<String> cancelled = new ArrayList<>();

    private String pump(String input, int chunk) throws IOException {
        InputStream in = new CancelWatch(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                Set.of("execute_write", "execute_ddl"), token -> cancelled.add(String.valueOf(token)));
        StringBuilder out = new StringBuilder();
        byte[] buf = new byte[chunk];
        for (int n; (n = in.read(buf, 0, chunk)) >= 0; ) {
            out.append(new String(buf, 0, n, StandardCharsets.UTF_8));
        }
        return out.toString();
    }

    private static String call(Object id, String tool, String token) {
        String meta = token == null ? "" : ",\"_meta\":{\"progressToken\":" + token + "}";
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                + "\",\"arguments\":{\"sql\":\"UPDATE t SET a = 1 WHERE id = 1\"}" + meta + "}}\n";
    }

    private static String cancel(Object id) {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":" + id
                + ",\"reason\":\"timeout\"}}\n";
    }

    @Test
    void reportsTheProgressTokenOfACancelledWrite() throws IOException {
        String input = call(7, "execute_write", "\"abc\"") + call(8, "execute_ddl", "12") + cancel(8) + cancel(7);
        assertThat(pump(input, 5)).isEqualTo(input);
        assertThat(cancelled).containsExactly("12", "abc");
    }

    @Test
    void stringIdsAndCallsWithoutAToken() throws IOException {
        pump(call("\"r-1\"", "execute_write", null) + cancel("\"r-1\""), 4096);
        assertThat(cancelled).containsExactly("null");
    }

    @Test
    void ignoresOtherToolsUnknownIdsAndBrokenLines() throws IOException {
        String input = call(1, "run_query", "1") + cancel(1) + cancel(99) + "{not json tools/call\n"
                + call(2, "execute_write", "2") + cancel("\"2\"");
        assertThat(pump(input, 1)).isEqualTo(input);
        assertThat(cancelled).isEmpty();
    }
}
