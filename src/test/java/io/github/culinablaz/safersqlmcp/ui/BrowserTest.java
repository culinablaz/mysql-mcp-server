package io.github.culinablaz.safersqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;

class BrowserTest {

    private static final String URL = "http://127.0.0.1:5000/#code=abc&proposal=0a1b";
    private static final String APP = "--app=" + URL;
    private static final Predicate<String> NOTHING = path -> false;

    private static Predicate<String> only(String... paths) {
        return Set.of(paths)::contains;
    }

    @Test
    void macUsesAnAppWindowWhenAChromiumBrowserIsInstalled() {
        assertThat(Browser.command(URL, Map.of(), "Mac OS X", only("/Applications/Microsoft Edge.app")))
                .containsExactly("/usr/bin/open", "-na", "/Applications/Microsoft Edge.app", "--args", APP,
                        Browser.WINDOW_SIZE);
        assertThat(Browser.command(URL, Map.of("HOME", "/Users/ann"), "Mac OS X",
                only("/Users/ann/Applications/Google Chrome.app")))
                .containsSequence("/usr/bin/open", "-na", "/Users/ann/Applications/Google Chrome.app");
        // Chrome first when there are several.
        assertThat(Browser.command(URL, Map.of(), "Mac OS X",
                only("/Applications/Brave Browser.app", "/Applications/Google Chrome.app")))
                .contains("/Applications/Google Chrome.app");
        assertThat(Browser.command(URL, Map.of(), "Mac OS X", NOTHING)).containsExactly("/usr/bin/open", URL);
    }

    @Test
    void windowsUsesEdgeOrChromeAsAnAppWindow() {
        Map<String, String> env = Map.of("ProgramFiles", "C:\\Program Files", "ProgramFiles(x86)",
                "C:\\Program Files (x86)", "LOCALAPPDATA", "C:\\Users\\ann\\AppData\\Local");
        String edge = "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe";
        String chrome = "C:\\Users\\ann\\AppData\\Local\\Google\\Chrome\\Application\\chrome.exe";
        assertThat(Browser.command(URL, env, "Windows 11", only(edge))).containsExactly(edge, APP,
                Browser.WINDOW_SIZE);
        assertThat(Browser.command(URL, env, "Windows 11", only(edge, chrome))).startsWith(chrome);
        assertThat(Browser.command(URL, env, "Windows 11", NOTHING))
                .containsExactly("rundll32", "url.dll,FileProtocolHandler", URL);
    }

    @Test
    void linuxLooksForAChromiumBrowserOnThePath() {
        Map<String, String> env = Map.of("DISPLAY", ":0", "PATH", "relative:/usr/local/bin:/snap/bin");
        assertThat(Browser.command(URL, env, "Linux", only("/snap/bin/chromium", "/usr/bin/xdg-open")))
                .containsExactly("/snap/bin/chromium", APP, Browser.WINDOW_SIZE);
        // Relative PATH entries are never used.
        assertThat(Browser.command(URL, env, "Linux", only("relative/chromium", "/usr/bin/xdg-open")))
                .containsExactly("/usr/bin/xdg-open", URL);
        assertThat(Browser.command(URL, env, "Linux", NOTHING)).isNull();
    }

    @Test
    void linuxWithoutAGraphicalSessionHasNoBrowser() {
        assertThat(Browser.command(URL, Map.of("PATH", "/usr/bin"), "Linux",
                only("/usr/bin/chromium", "/usr/bin/xdg-open"))).isNull();
    }

    @Test
    void browserVariableWins() {
        assertThat(Browser.command(URL, Map.of("BROWSER", "firefox --new-tab"), "Linux", path -> true))
                .containsExactly("firefox", "--new-tab", URL);
        assertThat(Browser.command(URL, Map.of("BROWSER", "/opt/open-it --url=%s:/usr/bin/other"), "Mac OS X",
                path -> true)).containsExactly("/opt/open-it", "--url=" + URL);
    }
}
