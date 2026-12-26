package io.github.culinablaz.safersqlmcp.approval;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Which editors get the approval card; every other one asks in the setup window. */
class CardEditorsTest {

    @ParameterizedTest
    @CsvSource({
            "Visual Studio Code, 1.117.0, true, true",
            "Visual Studio Code, 1.151.0, true, true",
            "Visual Studio Code - Insiders, 1.152.0-insider, true, true",
            "code-server, 1.151.0, true, true",
            "Visual Studio Code, 2.0.0, true, true",
            "Visual Studio Code, 1.151.0, false, false",
            "Visual Studio Code, 1.116.9, true, false",
            "Visual Studio Code, 0.200.0, true, false",
            "Visual Studio Code, 1, true, false",
            "Visual Studio Code, new, true, false",
            "Visual Studio Code, '', true, false",
            "Visual Studio Code, , true, false",
            "visual studio code, 1.151.0, true, false",
            "vscode-agent-host, 1.151.0, true, false",
            "cursor-vscode, 3.6.1, true, false",
            "copilot-cli, 1.0.129, true, false",
            "claude-code, 2.1.358, true, false",
            ", 1.151.0, true, false"})
    void onlyTriedEditorsThatDrawCardsGetIt(String name, String version, boolean draws, boolean expected) {
        assertThat(CardEditors.include(name, version, draws)).isEqualTo(expected);
    }
}
