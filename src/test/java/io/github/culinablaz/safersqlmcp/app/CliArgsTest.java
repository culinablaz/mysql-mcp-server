package io.github.culinablaz.safersqlmcp.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CliArgsTest {

    @Test
    void parsesFlags() {
        assertThat(CliArgs.parse(new String[] {"--config", "/x/config.yaml"}))
                .isEqualTo(new CliArgs("/x/config.yaml", false, false, false));
        assertThat(CliArgs.parse(new String[] {"--config=/y.yaml", "--check"}))
                .isEqualTo(new CliArgs("/y.yaml", false, false, true));
        assertThat(CliArgs.parse(new String[] {"--version"}).version()).isTrue();
        assertThat(CliArgs.parse(new String[] {"-h"}).help()).isTrue();
        assertThat(CliArgs.parse(new String[0])).isEqualTo(new CliArgs(null, false, false, false));
    }

    @Test
    void parsesSetupUiFlags() {
        CliArgs ui = CliArgs.parse(new String[] {"--ui", "--ui-port", "8765", "--no-browser", "--config", "/c.yaml"});
        assertThat(ui).isEqualTo(new CliArgs("/c.yaml", false, false, false, true, false, 8765, false));
        assertThat(CliArgs.parse(new String[] {"--ui"}))
                .isEqualTo(new CliArgs(null, false, false, false, true, false, 0, true));
        assertThat(CliArgs.parse(new String[] {"setup"})).isEqualTo(CliArgs.parse(new String[] {"--ui"}));
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"--ui", "--check"})).hasMessageContaining("either");
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"--ui-port"})).hasMessageContaining("port number");
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"--ui-port", "x"})).hasMessageContaining("port number");
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"--ui-port", "70000"})).hasMessageContaining("65535");
    }

    @Test
    void aPersonInATerminalGetsTheSetupPageAndAnEditorGetsTheServer() {
        CliArgs bare = CliArgs.parse(new String[] {"--config", "/c.yaml"});
        assertThat(bare.setup(true)).isTrue();
        assertThat(bare.setup(false)).isFalse();

        CliArgs serve = CliArgs.parse(new String[] {"serve", "--config", "/c.yaml"});
        assertThat(serve).isEqualTo(new CliArgs("/c.yaml", false, false, false, false, true, 0, true));
        assertThat(serve.setup(true)).isFalse();

        assertThat(CliArgs.parse(new String[] {"setup"}).setup(false)).isTrue();
        for (String flag : new String[] {"--check", "--version", "--help"}) {
            assertThat(CliArgs.parse(new String[] {flag}).setup(true)).as(flag).isFalse();
        }
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"setup", "serve"})).hasMessageContaining("either");
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"serve", "--check"})).hasMessageContaining("either");
    }

    @Test
    void rejectsUnknownOrIncompleteFlags() {
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"--nope"})).hasMessageContaining("unknown argument");
        assertThatThrownBy(() -> CliArgs.parse(new String[] {"--config"})).hasMessageContaining("needs a file path");
    }
}
