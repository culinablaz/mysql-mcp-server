package io.github.culinablaz.safersqlmcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class UnlistedToolTest {

    private static String through(String... writes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (OutputStream filter = new UnlistedTool(out, "card")) {
            for (String s : writes) {
                filter.write(s.getBytes(StandardCharsets.UTF_8));
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void theToolIsLeftOutOfTheListHoweverTheMessageIsWritten() throws Exception {
        assertThat(through("{\"id\":1,\"result\":{\"tools\":[{\"name\":\"a\"},{\"na", "me\":\"card\"},{\"name\":\"b\"}]}}", "\n"))
                .isEqualTo("{\"id\":1,\"result\":{\"tools\":[{\"name\":\"a\"},{\"name\":\"b\"}]}}\n");
    }

    @Test
    void otherMessagesPassUnchanged() throws Exception {
        String messages = "{\"result\": {\"content\": [\"card\"]}}\n{\"result\":{\"tools\":[ {\"name\":\"cards\"} ]}}\nč\n";
        assertThat(through(messages)).isEqualTo(messages);
    }
}
