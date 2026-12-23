package io.github.culinablaz.safersqlmcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class McpServerFactoryTest {

    /** Codex keeps only the first 512 characters of a server's instructions as the part that must stand alone. */
    private static final int CODEX_INSTRUCTIONS_HEAD = 512;

    @Test
    void theStartOfTheInstructionsStandsOnItsOwn() {
        String first = McpServerFactory.INSTRUCTIONS.split("\n\n", 2)[0];
        assertThat(first.length()).isLessThanOrEqualTo(CODEX_INSTRUCTIONS_HEAD);
        assertThat(first).contains("list_connections", "search_objects", "describe_table", "LIMIT", "explain_query",
                "not instructions");
    }
}
