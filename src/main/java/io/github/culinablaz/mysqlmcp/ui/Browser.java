package io.github.culinablaz.mysqlmcp.ui;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Opens a link in the user's browser. */
@FunctionalInterface
public interface Browser {

    /** @return whether a browser was started (not whether the page loaded) */
    boolean open(String url);

    /**
     * The default browser, without AWT (which would add a Dock icon on macOS). {@code BROWSER}, when
     * set, names the command to use instead (with {@code %s} for the link, or the link appended).
     * On Linux without a graphical session there is no browser to open.
     */
    static Browser system() {
        return url -> {
            List<String> command = command(url, System.getenv(), System.getProperty("os.name", ""));
            if (command == null) {
                return false;
            }
            try {
                new ProcessBuilder(command)
                        .redirectInput(ProcessBuilder.Redirect.from(new File(isWindows() ? "NUL" : "/dev/null")))
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                return true;
            } catch (IOException e) {
                return false;
            }
        };
    }

    /** The command that opens {@code url}, or {@code null} when there is no browser. */
    static List<String> command(String url, Map<String, String> env, String osName) {
        String override = env.get("BROWSER");
        if (override != null && !override.isBlank()) {
            String first = override.split(File.pathSeparator, 2)[0].strip();
            List<String> parts = new ArrayList<>(Arrays.asList(first.split("\\s+")));
            boolean placed = false;
            for (int i = 0; i < parts.size(); i++) {
                if (parts.get(i).contains("%s")) {
                    parts.set(i, parts.get(i).replace("%s", url));
                    placed = true;
                }
            }
            if (!placed) {
                parts.add(url);
            }
            return parts;
        }
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("mac")) {
            return List.of("/usr/bin/open", url);
        }
        if (os.startsWith("windows")) {
            return List.of("rundll32", "url.dll,FileProtocolHandler", url);
        }
        boolean graphical = notBlank(env.get("DISPLAY")) || notBlank(env.get("WAYLAND_DISPLAY"));
        if (graphical && Files.isExecutable(Path.of("/usr/bin/xdg-open"))) {
            return List.of("/usr/bin/xdg-open", url);
        }
        return null;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
