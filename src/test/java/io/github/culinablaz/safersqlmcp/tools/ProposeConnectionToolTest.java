package io.github.culinablaz.safersqlmcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import io.github.culinablaz.safersqlmcp.config.ConfigKeys;

class ProposeConnectionToolTest {

    /** The tool offers exactly the settings the setup page reviews, so neither can grow without the other. */
    @Test
    void theToolTakesExactlyTheProposableSettings() {
        assertThat(ProposeConnectionTool.FIELDS.keySet()).containsExactlyElementsOf(ConfigKeys.PROPOSABLE);
    }
}
