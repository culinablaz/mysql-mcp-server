package io.github.culinablaz.safersqlmcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/** What the client is told of the approval card, by who it says it is. */
class CardForClientTest {

    private static final String LIST = "{\"id\":1,\"result\":{\"tools\":[{\"name\":\"execute_write\",\"_meta\":{\"ui\":1}},"
            + "{\"name\":\"approval_card\"},{\"name\":\"list_connections\"}]}}\n";
    private static final String WITHOUT = "{\"id\":1,\"result\":{\"tools\":[{\"name\":\"execute_write\"},"
            + "{\"name\":\"list_connections\"}]}}\n";

    private static String initialize(String name, String extensions) {
        return "{\"id\":0,\"method\":\"initialize\",\"params\":{\"capabilities\":{\"extensions\":{" + extensions
                + "}},\"clientInfo\":{\"name\":\"" + name + "\",\"version\":\"1.151.0\"}}}\n";
    }

    private static final String VIEWS = "\"io.modelcontextprotocol/ui\":{}";

    /** What the client gets of {@code answers} after it sent {@code sent}; the answers arrive in two writes. */
    private static String told(String sent, String answers) throws IOException {
        CardForClient card = new CardForClient();
        byte[] in = sent.getBytes(StandardCharsets.UTF_8);
        assertThat(card.watch(new ByteArrayInputStream(in)).readAllBytes()).as("passed on unchanged").isEqualTo(in);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (OutputStream filter = card.filter(out)) {
            byte[] bytes = answers.getBytes(StandardCharsets.UTF_8);
            filter.write(bytes, 0, bytes.length / 2);
            filter.write(bytes, bytes.length / 2, bytes.length - bytes.length / 2);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aListedEditorIsToldEverything() throws Exception {
        assertThat(told(initialize("Visual Studio Code", VIEWS), LIST)).isEqualTo(LIST);
    }

    @Test
    void everyOtherClientSeesNoTraceOfTheCard() throws Exception {
        assertThat(told(initialize("cursor-vscode", VIEWS), LIST)).isEqualTo(WITHOUT);
        assertThat(told(initialize("Visual Studio Code", ""), LIST)).as("draws no cards").isEqualTo(WITHOUT);
        assertThat(told("", LIST)).as("before it says who it is").isEqualTo(WITHOUT);
        assertThat(told("{\"initialize\"\n", LIST)).as("unreadable").isEqualTo(WITHOUT);
        assertThat(told("", "{\"result\":{\"capabilities\":{\"resources\":{},\"tools\":{}}}}\n"))
                .isEqualTo("{\"result\":{\"capabilities\":{\"tools\":{}}}}\n");
    }

    @Test
    void theFirstNameCounts() throws Exception {
        assertThat(told(initialize("cursor-vscode", VIEWS) + initialize("Visual Studio Code", VIEWS), LIST))
                .isEqualTo(WITHOUT);
    }

    @Test
    void otherMessagesPassUnchanged() throws Exception {
        String messages = "{\"result\": {\"content\": [\"tools\", \"approval_card\"]}}\nč\n";
        assertThat(told("", messages)).isEqualTo(messages);
    }
}
