package io.github.culinablaz.mysqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class BrowserTest {

    private static final String URL = "http://127.0.0.1:5000/#code=abc";

    @Test
    void usesTheSystemOpener() {
        assertThat(Browser.command(URL, Map.of(), "Mac OS X")).containsExactly("/usr/bin/open", URL);
        assertThat(Browser.command(URL, Map.of(), "Windows 11")).containsExactly("rundll32", "url.dll,FileProtocolHandler",
                URL);
    }

    @Test
    void linuxWithoutAGraphicalSessionHasNoBrowser() {
        assertThat(Browser.command(URL, Map.of(), "Linux")).isNull();
    }

    @Test
    void browserVariableWins() {
        assertThat(Browser.command(URL, Map.of("BROWSER", "firefox --new-tab"), "Linux"))
                .containsExactly("firefox", "--new-tab", URL);
        assertThat(Browser.command(URL, Map.of("BROWSER", "/opt/open-it --url=%s:/usr/bin/other"), "Mac OS X"))
                .containsExactly("/opt/open-it", "--url=" + URL);
    }
}
