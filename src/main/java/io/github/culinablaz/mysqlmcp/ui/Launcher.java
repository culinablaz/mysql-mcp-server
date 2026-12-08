package io.github.culinablaz.mysqlmcp.ui;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * "Add to app launcher": an entry that opens the setup page for this config, so people find it in
 * their app menu (Linux), Launchpad and Spotlight (macOS) or Start menu (Windows) instead of
 * remembering {@code --ui}. Everything goes into the user's own folders; nothing needs admin rights.
 */
final class Launcher {

    static final String NAME = "MySQL MCP Setup";
    static final String ID = "mysql-mcp-setup";
    private static final String COMMENT = "Manage the database connections of mysql-mcp-server";

    enum Os { LINUX, MAC, WINDOWS, OTHER }

    /** Runs a command with extra environment variables; returns its exit code and output. */
    @FunctionalInterface
    interface Runner {
        Result run(List<String> command, Map<String, String> env) throws IOException, InterruptedException;

        record Result(int exitCode, String output) {
        }
    }

    private final Os os;
    private final String java;
    private final List<String> args;
    private final boolean fromJar;
    private final Path home;
    private final Map<String, String> env;
    private final Runner runner;

    Launcher(Os os, String java, List<String> args, boolean fromJar, Path home, Map<String, String> env,
            Runner runner) {
        this.os = os;
        this.java = java;
        this.args = List.copyOf(args);
        this.fromJar = fromJar;
        this.home = home;
        this.env = Map.copyOf(env);
        this.runner = runner;
    }

    /** No launcher at all. */
    static Launcher none() {
        return new Launcher(Os.OTHER, "java", List.of(), true, Path.of(""), Map.of(), (command, vars) -> {
            throw new IOException("No launcher here");
        });
    }

    static Launcher detect(ClientSetup client) {
        return new Launcher(os(System.getProperty("os.name", "")), client.java(), client.uiArgs(), client.fromJar(),
                Path.of(System.getProperty("user.home")), System.getenv(), Launcher::exec);
    }

    static Os os(String osName) {
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) {
            return Os.WINDOWS;
        }
        if (os.startsWith("mac")) {
            return Os.MAC;
        }
        if (os.contains("linux") || os.contains("bsd")) {
            return Os.LINUX;
        }
        return Os.OTHER;
    }

    // ---------------------------------------------------------------- state

    /** Why there can be no launcher here, or {@code null}. */
    String unavailableReason() {
        if (!fromJar) {
            return "Run the server from its jar to add the setup page to your app launcher.";
        }
        return switch (os) {
            case OTHER -> "Not available on this system.";
            case WINDOWS -> blank(env.get("APPDATA")) || blank(env.get("LOCALAPPDATA"))
                    ? "APPDATA and LOCALAPPDATA are not set, so the Start menu folder is unknown." : null;
            case LINUX, MAC -> java.contains("\n") || args.stream().anyMatch(a -> a.contains("\n"))
                    ? "The path of the jar or config contains a line break." : null;
        };
    }

    Map<String, Object> describe() {
        Map<String, Object> out = new LinkedHashMap<>();
        String reason = unavailableReason();
        out.put("supported", reason == null);
        out.put("reason", reason);
        out.put("where", switch (os) {
            case LINUX -> "your app menu";
            case MAC -> "Launchpad and Spotlight";
            case WINDOWS -> "the Start menu";
            case OTHER -> null;
        });
        if (reason == null) {
            Path entry = entry();
            out.put("location", entry.toString());
            out.put("installed", Files.exists(entry));
            out.put("current", current());
        } else {
            out.put("installed", false);
        }
        return out;
    }

    /** The file people see: the desktop entry, the app bundle or the shortcut. */
    Path entry() {
        return switch (os) {
            case LINUX -> dataHome().resolve("applications").resolve(ID + ".desktop");
            case MAC -> home.resolve("Applications").resolve(NAME + ".app");
            case WINDOWS -> Path.of(env.get("APPDATA"), "Microsoft", "Windows", "Start Menu", "Programs",
                    NAME + ".lnk");
            case OTHER -> throw new IllegalStateException("No launcher on this system");
        };
    }

    /** Whether the launcher runs this jar with this config ({@code null} when that cannot be read back). */
    private Boolean current() {
        try {
            return switch (os) {
                case LINUX -> Files.exists(entry()) ? Files.readString(entry()).equals(desktopFile()) : null;
                case MAC -> {
                    Path script = macScript();
                    yield Files.exists(script) ? Files.readString(script).equals(macLauncher()) : null;
                }
                default -> null;
            };
        } catch (IOException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- install and remove

    /** Adds the launcher, or brings an existing one up to date. */
    void install() throws IOException {
        String reason = unavailableReason();
        if (reason != null) {
            throw new IOException(reason);
        }
        switch (os) {
            case LINUX -> installLinux();
            case MAC -> installMac();
            case WINDOWS -> installWindows();
            case OTHER -> throw new IOException("Not available on this system.");
        }
    }

    void uninstall() throws IOException {
        if (unavailableReason() != null) {
            return;
        }
        switch (os) {
            case LINUX -> {
                Files.deleteIfExists(entry());
                Files.deleteIfExists(linuxIcon());
            }
            case MAC -> deleteTree(entry());
            case WINDOWS -> {
                Files.deleteIfExists(entry());
                Files.deleteIfExists(windowsIcon());
            }
            case OTHER -> {
            }
        }
    }

    // ---------------------------------------------------------------- Linux (freedesktop.org)

    private Path dataHome() {
        String xdg = env.get("XDG_DATA_HOME");
        return blank(xdg) || !Path.of(xdg).isAbsolute() ? home.resolve(".local").resolve("share") : Path.of(xdg);
    }

    private Path linuxIcon() {
        return dataHome().resolve("icons").resolve("hicolor").resolve("256x256").resolve("apps").resolve(ID + ".png");
    }

    private void installLinux() throws IOException {
        Path icon = linuxIcon();
        Files.createDirectories(icon.getParent());
        Files.write(icon, AppIcon.png(256));
        Path entry = entry();
        Files.createDirectories(entry.getParent());
        writeAtomically(entry, desktopFile());
    }

    String desktopFile() {
        List<String> command = new ArrayList<>();
        command.add(java);
        command.addAll(args);
        String exec = String.join(" ", command.stream().map(Launcher::desktopArg).toList());
        return "[Desktop Entry]\n"
                + "Type=Application\n"
                + "Version=1.0\n"
                + "Name=" + NAME + "\n"
                + "Comment=" + COMMENT + "\n"
                + "Exec=" + desktopString(exec) + "\n"
                + "Icon=" + desktopString(linuxIcon().toString()) + "\n"
                + "Terminal=false\n"
                + "Categories=Development;Database;\n"
                + "StartupNotify=false\n";
    }

    /** One argument of a desktop entry's {@code Exec} key: always quoted, with its reserved characters escaped. */
    static String desktopArg(String arg) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : arg.toCharArray()) {
            switch (c) {
                case '"', '`', '$', '\\' -> b.append('\\').append(c);
                case '%' -> b.append("%%");
                default -> b.append(c);
            }
        }
        return b.append('"').toString();
    }

    /** The general escaping of a desktop entry string value, applied after the {@code Exec} quoting. */
    static String desktopString(String value) {
        return value.replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n");
    }

    // ---------------------------------------------------------------- macOS (an app bundle)

    private Path macScript() {
        return entry().resolve("Contents").resolve("MacOS").resolve(ID);
    }

    private void installMac() throws IOException {
        Path bundle = entry();
        Path contents = bundle.resolve("Contents");
        Files.createDirectories(contents.resolve("MacOS"));
        Files.createDirectories(contents.resolve("Resources"));
        Files.writeString(contents.resolve("Info.plist"), infoPlist(), StandardCharsets.UTF_8);
        Files.write(contents.resolve("Resources").resolve("icon.icns"), AppIcon.icns());
        Path script = macScript();
        writeAtomically(script, macLauncher());
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        // Finder and the Dock cache bundles by modification time.
        Files.setLastModifiedTime(bundle, FileTime.from(Instant.now()));
    }

    String macLauncher() {
        List<String> command = new ArrayList<>();
        command.add(java);
        command.addAll(args);
        return "#!/bin/sh\n"
                + "# Opens the mysql-mcp-server setup page. Added from the setup page; remove it there or delete this app.\n"
                + "exec " + String.join(" ", command.stream().map(Launcher::shQuote).toList()) + "\n";
    }

    static String shQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    static String infoPlist() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                  <key>CFBundleName</key><string>%s</string>
                  <key>CFBundleDisplayName</key><string>%s</string>
                  <key>CFBundleIdentifier</key><string>io.github.culinablaz.%s</string>
                  <key>CFBundleExecutable</key><string>%s</string>
                  <key>CFBundleIconFile</key><string>icon</string>
                  <key>CFBundlePackageType</key><string>APPL</string>
                  <key>CFBundleShortVersionString</key><string>1.0</string>
                  <key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
                  <key>LSUIElement</key><true/>
                </dict>
                </plist>
                """.formatted(NAME, NAME, ID, ID);
    }

    // ---------------------------------------------------------------- Windows (a Start menu shortcut)

    private Path windowsIcon() {
        return Path.of(env.get("LOCALAPPDATA"), "mysql-mcp-server", ID + ".ico");
    }

    /**
     * The shortcut is written by Windows' own shell object through PowerShell. The script is fixed;
     * the paths go in as environment variables, so nothing in them is read as code.
     */
    static final String SHORTCUT_SCRIPT = "$s = (New-Object -ComObject WScript.Shell).CreateShortcut($env:MCP_LNK); "
            + "$s.TargetPath = $env:MCP_TARGET; $s.Arguments = $env:MCP_ARGS; $s.IconLocation = $env:MCP_ICON; "
            + "$s.WorkingDirectory = $env:MCP_DIR; $s.Description = $env:MCP_DESCRIPTION; $s.Save()";

    private void installWindows() throws IOException {
        Path icon = windowsIcon();
        Files.createDirectories(icon.getParent());
        Files.write(icon, AppIcon.ico());
        Path entry = entry();
        Files.createDirectories(entry.getParent());
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("MCP_LNK", entry.toString());
        vars.put("MCP_TARGET", windowless(java));
        vars.put("MCP_ARGS", String.join(" ", args.stream().map(Launcher::windowsArg).toList()));
        vars.put("MCP_ICON", icon + ",0");
        vars.put("MCP_DIR", icon.getParent().toString());
        vars.put("MCP_DESCRIPTION", COMMENT);
        Runner.Result r;
        try {
            r = runner.run(List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-Command", SHORTCUT_SCRIPT), vars);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Stopped while creating the shortcut.");
        }
        if (r.exitCode() != 0 || !Files.exists(entry)) {
            String detail = r.output().strip();
            throw new IOException("Windows could not create the shortcut" + (detail.isEmpty() ? "." : ": "
                    + detail.lines().reduce((a, b) -> b).orElse("")));
        }
    }

    /** {@code javaw.exe} next to {@code java.exe}: the same Java without a console window. */
    static String windowless(String java) {
        String lower = java.toLowerCase(Locale.ROOT);
        if (lower.endsWith("\\java.exe") || lower.endsWith("/java.exe")) {
            return java.substring(0, java.length() - "java.exe".length()) + "javaw.exe";
        }
        return java;
    }

    /** One argument of a Windows command line, quoted the way the C runtime splits it again. */
    static String windowsArg(String arg) {
        if (!arg.isEmpty() && arg.chars().noneMatch(c -> c == ' ' || c == '\t' || c == '"')) {
            return arg;
        }
        StringBuilder b = new StringBuilder("\"");
        int backslashes = 0;
        for (char c : arg.toCharArray()) {
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                b.append("\\".repeat(backslashes * 2 + 1)).append('"');
            } else {
                b.append("\\".repeat(backslashes)).append(c);
            }
            backslashes = 0;
        }
        return b.append("\\".repeat(backslashes * 2)).append('"').toString();
    }

    // ---------------------------------------------------------------- helpers

    private static void writeAtomically(Path file, String text) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static Runner.Result exec(List<String> command, Map<String, String> vars)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
        pb.environment().putAll(vars);
        Process p = pb.start();
        p.getOutputStream().close();
        byte[] output;
        try (InputStream in = p.getInputStream()) {
            output = in.readNBytes(16 * 1024);
        }
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            return new Runner.Result(-1, "timed out");
        }
        return new Runner.Result(p.exitValue(), new String(output, StandardCharsets.UTF_8));
    }
}
