package io.github.culinablaz.safersqlmcp.ui;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/** Opens a link in the user's browser. */
@FunctionalInterface
public interface Browser {

    /** The size of the setup page's own window. */
    String WINDOW_SIZE = "--window-size=1100,820";

    /** @return whether a browser was started (not whether the page loaded) */
    boolean open(String url);

    /**
     * The setup page in a window of its own, like a dialog, when a Chromium-based browser (Chrome,
     * Edge, Chromium, Brave) is installed: its app mode shows the page without tabs or an address
     * bar. Otherwise the default browser opens it in a tab. No AWT (which would add a Dock icon on
     * macOS). {@code BROWSER}, when set, names the command to use instead (with {@code %s} for the
     * link, or the link appended). On Linux without a graphical session there is no browser to open.
     */
    static Browser system() {
        return url -> {
            List<String> command = command(url, System.getenv(), System.getProperty("os.name", ""),
                    Browser::installed);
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

    /**
     * The command that opens {@code url}, or {@code null} when there is no browser.
     *
     * @param installed whether a program or app bundle exists at a path
     */
    static List<String> command(String url, Map<String, String> env, String osName, Predicate<String> installed) {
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
        String app = "--app=" + url;
        if (os.startsWith("mac")) {
            List<String> places = new ArrayList<>(List.of("/Applications"));
            if (notBlank(env.get("HOME"))) {
                places.add(env.get("HOME") + "/Applications");
            }
            for (String name : List.of("Google Chrome", "Microsoft Edge", "Chromium", "Brave Browser")) {
                for (String place : places) {
                    String bundle = place + "/" + name + ".app";
                    if (installed.test(bundle)) {
                        // -n hands the arguments over even when the browser is already running.
                        return List.of("/usr/bin/open", "-na", bundle, "--args", app, WINDOW_SIZE);
                    }
                }
            }
            return List.of("/usr/bin/open", url);
        }
        if (os.startsWith("windows")) {
            List<String> candidates = new ArrayList<>();
            for (String base : List.of("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")) {
                if (notBlank(env.get(base))) {
                    candidates.add(env.get(base) + "\\Google\\Chrome\\Application\\chrome.exe");
                }
            }
            for (String base : List.of("ProgramFiles(x86)", "ProgramFiles")) {
                if (notBlank(env.get(base))) {
                    candidates.add(env.get(base) + "\\Microsoft\\Edge\\Application\\msedge.exe");
                }
            }
            for (String base : List.of("ProgramFiles", "LOCALAPPDATA")) {
                if (notBlank(env.get(base))) {
                    candidates.add(env.get(base) + "\\BraveSoftware\\Brave-Browser\\Application\\brave.exe");
                }
            }
            for (String exe : candidates) {
                if (installed.test(exe)) {
                    return List.of(exe, app, WINDOW_SIZE);
                }
            }
            return List.of("rundll32", "url.dll,FileProtocolHandler", url);
        }
        boolean graphical = notBlank(env.get("DISPLAY")) || notBlank(env.get("WAYLAND_DISPLAY"));
        if (!graphical) {
            return null;
        }
        String path = env.getOrDefault("PATH", "");
        for (String name : List.of("google-chrome", "google-chrome-stable", "microsoft-edge", "microsoft-edge-stable",
                "chromium", "chromium-browser", "brave-browser")) {
            for (String dir : path.split(":")) {
                if (dir.startsWith("/") && installed.test(dir + "/" + name)) {
                    return List.of(dir + "/" + name, app, WINDOW_SIZE);
                }
            }
        }
        if (installed.test("/usr/bin/xdg-open")) {
            return List.of("/usr/bin/xdg-open", url);
        }
        return null;
    }

    private static boolean installed(String path) {
        try {
            return Files.isExecutable(Path.of(path));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
