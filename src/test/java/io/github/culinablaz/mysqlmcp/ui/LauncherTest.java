package io.github.culinablaz.mysqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;
import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.culinablaz.mysqlmcp.config.SecretResolver;

/** "Add to app launcher" on each system, written into a temporary home folder. */
class LauncherTest {

    /** Paths with every character the launcher formats treat specially. */
    private static final String JAVA = "/opt/jdk 21/bin/java";
    private static final List<String> ARGS = List.of("-Xmx64m", "-jar", "/home/a b/it's \"q\" $HOME `id` 100%\\x.jar",
            "--ui", "--config", "/home/a b/config.yaml");

    @TempDir
    Path home;

    private Launcher linux(Map<String, String> env, String java, List<String> args) {
        return new Launcher(Launcher.Os.LINUX, java, args, true, home, env, (c, e) -> {
            throw new AssertionError("no commands on Linux");
        });
    }

    private Launcher linux() {
        return linux(Map.of(), JAVA, ARGS);
    }

    // ---------------------------------------------------------------- Linux

    @Test
    void linuxGetsADesktopEntryInTheAppMenu() throws IOException {
        Launcher l = linux();
        assertThat(l.describe()).containsEntry("supported", true).containsEntry("installed", false)
                .containsEntry("where", "your app menu");

        l.install();

        Path entry = home.resolve(".local/share/applications/mysql-mcp-setup.desktop");
        Path icon = home.resolve(".local/share/icons/hicolor/256x256/apps/mysql-mcp-setup.png");
        assertThat(l.describe()).containsEntry("installed", true).containsEntry("current", true)
                .containsEntry("location", entry.toString());
        String text = Files.readString(entry);
        assertThat(text).startsWith("[Desktop Entry]\n").contains("Type=Application\n", "Name=MySQL MCP Setup\n",
                "Terminal=false\n", "Icon=" + icon + "\n");
        assertThat(image(Files.readAllBytes(icon)).getWidth()).isEqualTo(256);

        String exec = text.lines().filter(s -> s.startsWith("Exec=")).findFirst().orElseThrow().substring(5);
        List<String> command = new ArrayList<>(List.of(JAVA));
        command.addAll(ARGS);
        assertThat(parseExec(exec)).isEqualTo(command);
    }

    @Test
    void linuxFollowsXdgDataHome() throws IOException {
        Path data = home.resolve("data");
        Launcher l = linux(Map.of("XDG_DATA_HOME", data.toString()), JAVA, ARGS);
        l.install();
        assertThat(data.resolve("applications/mysql-mcp-setup.desktop")).exists();
        // A relative XDG_DATA_HOME is invalid by the spec and ignored.
        assertThat(linux(Map.of("XDG_DATA_HOME", "rel"), JAVA, ARGS).entry())
                .isEqualTo(home.resolve(".local/share/applications/mysql-mcp-setup.desktop"));
    }

    @Test
    void aLauncherForAnotherJarIsShownAsOutOfDateAndUpdated() throws IOException {
        linux(Map.of(), JAVA, List.of("-jar", "/old/mysql-mcp-server.jar", "--ui")).install();
        Launcher now = linux();
        assertThat(now.describe()).containsEntry("installed", true).containsEntry("current", false);
        now.install();
        assertThat(now.describe()).containsEntry("current", true);
    }

    @Test
    void takingItOutDeletesTheEntryAndTheIcon() throws IOException {
        Launcher l = linux();
        l.install();
        l.uninstall();
        assertThat(home.resolve(".local/share/applications/mysql-mcp-setup.desktop")).doesNotExist();
        assertThat(home.resolve(".local/share/icons/hicolor/256x256/apps/mysql-mcp-setup.png")).doesNotExist();
        assertThat(l.describe()).containsEntry("installed", false);
        l.uninstall();
    }

    @Test
    void desktopArgumentsAreQuotedAndEscaped() {
        assertThat(Launcher.desktopArg("plain")).isEqualTo("\"plain\"");
        assertThat(Launcher.desktopArg("a\"b`c$d\\e%f")).isEqualTo("\"a\\\"b\\`c\\$d\\\\e%%f\"");
        // A literal backslash ends up as four, as the spec says.
        assertThat(Launcher.desktopString(Launcher.desktopArg("\\"))).isEqualTo("\"\\\\\\\\\"");
    }

    /**
     * Reads an {@code Exec} value back the way the Desktop Entry Specification does: string escapes
     * first, then quoted arguments with their backslash escapes, then {@code %%}.
     */
    private static List<String> parseExec(String value) {
        StringBuilder unescaped = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                char next = value.charAt(++i);
                unescaped.append(switch (next) {
                    case 's' -> ' ';
                    case 'n' -> '\n';
                    case 't' -> '\t';
                    case 'r' -> '\r';
                    default -> next;
                });
            } else {
                unescaped.append(c);
            }
        }
        List<String> out = new ArrayList<>();
        String s = unescaped.toString();
        int i = 0;
        while (i < s.length()) {
            if (s.charAt(i) == ' ') {
                i++;
                continue;
            }
            assertThat(s.charAt(i)).as("every argument is quoted").isEqualTo('"');
            StringBuilder arg = new StringBuilder();
            i++;
            while (s.charAt(i) != '"') {
                char c = s.charAt(i);
                if (c == '\\') {
                    char next = s.charAt(++i);
                    assertThat("\"`$\\").contains(String.valueOf(next));
                    arg.append(next);
                } else if (c == '%') {
                    assertThat(s.charAt(++i)).as("a literal %% in " + s).isEqualTo('%');
                    arg.append('%');
                } else {
                    assertThat("`$").doesNotContain(String.valueOf(c));
                    arg.append(c);
                }
                i++;
            }
            out.add(arg.toString());
            i++;
        }
        return out;
    }

    // ---------------------------------------------------------------- macOS

    private Launcher mac(String java, List<String> args) {
        return new Launcher(Launcher.Os.MAC, java, args, true, home, Map.of(), (c, e) -> {
            throw new AssertionError("no commands on macOS");
        });
    }

    @Test
    void macGetsAnAppBundleInApplications() throws Exception {
        Launcher l = mac(JAVA, ARGS);
        l.install();

        Path app = home.resolve("Applications/MySQL MCP Setup.app/Contents");
        assertThat(l.describe()).containsEntry("installed", true).containsEntry("current", true)
                .containsEntry("where", "Launchpad and Spotlight");
        DocumentBuilderFactory xml = DocumentBuilderFactory.newInstance();
        xml.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        var plist = xml.newDocumentBuilder().parse(app.resolve("Info.plist").toFile());
        String keys = plist.getDocumentElement().getTextContent();
        assertThat(keys).contains("CFBundleExecutable", "mysql-mcp-setup", "LSUIElement", "CFBundleIconFile");
        Path script = app.resolve("MacOS/mysql-mcp-setup");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(script))).isEqualTo("rwxr-xr-x");
        assertThat(Files.readString(script)).startsWith("#!/bin/sh\n");

        byte[] icns = Files.readAllBytes(app.resolve("Resources/icon.icns"));
        ByteBuffer b = ByteBuffer.wrap(icns).order(ByteOrder.BIG_ENDIAN);
        assertThat(new String(icns, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("icns");
        assertThat(b.getInt(4)).isEqualTo(icns.length);
        List<String> types = new ArrayList<>();
        int at = 8;
        while (at < icns.length) {
            String type = new String(icns, at, 4, StandardCharsets.US_ASCII);
            int length = b.getInt(at + 4);
            types.add(type + ":" + image(Arrays.copyOfRange(icns, at + 8, at + length)).getWidth());
            at += length;
        }
        assertThat(at).isEqualTo(icns.length);
        assertThat(types).containsExactly("ic07:128", "ic08:256", "ic09:512");

        l.uninstall();
        assertThat(home.resolve("Applications/MySQL MCP Setup.app")).doesNotExist();
    }

    @Test
    void theMacLauncherPassesEveryArgumentThroughTheShellUnchanged() throws Exception {
        Path sh = Path.of("/bin/sh");
        Path printf = Path.of("/usr/bin/printf");
        assumeTrue(Files.isExecutable(sh) && Files.isExecutable(printf));
        List<String> args = List.of("%s\\n", "it's", "a b", "$HOME", "`id`", "\"q\"", "back\\slash");
        Launcher l = mac(printf.toString(), args);
        l.install();

        Process p = new ProcessBuilder(sh.toString(),
                home.resolve("Applications/MySQL MCP Setup.app/Contents/MacOS/mysql-mcp-setup").toString())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(out.lines().toList()).containsExactlyElementsOf(args.subList(1, args.size()));
    }

    // ---------------------------------------------------------------- Windows

    private final List<List<String>> commands = new ArrayList<>();
    private final List<Map<String, String>> envs = new ArrayList<>();

    private Launcher windows(Map<String, String> env, int exitCode, String output) {
        return new Launcher(Launcher.Os.WINDOWS, "C:\\Program Files\\Java\\jdk-21\\bin\\java.exe",
                List.of("-Xmx64m", "-jar", "C:\\Users\\Ann Lee\\mysql-mcp-server.jar", "--ui", "--config",
                        "C:\\Users\\Ann Lee\\.config\\mysql-mcp-server\\config.yaml"),
                true, home, env, (command, vars) -> {
                    commands.add(command);
                    envs.add(vars);
                    if (exitCode == 0) {
                        Files.writeString(Path.of(vars.get("MCP_LNK")), "shortcut");
                    }
                    return new Launcher.Runner.Result(exitCode, output);
                });
    }

    private Map<String, String> windowsEnv() {
        return Map.of("APPDATA", home.resolve("Roaming").toString(), "LOCALAPPDATA", home.resolve("Local").toString());
    }

    @Test
    void windowsGetsAStartMenuShortcutMadeByTheShell() throws IOException {
        Launcher l = windows(windowsEnv(), 0, "");
        l.install();

        Path lnk = home.resolve("Roaming/Microsoft/Windows/Start Menu/Programs/MySQL MCP Setup.lnk");
        Path ico = home.resolve("Local/mysql-mcp-server/mysql-mcp-setup.ico");
        assertThat(l.describe()).containsEntry("installed", true).containsEntry("where", "the Start menu")
                .containsEntry("location", lnk.toString());
        assertThat(commands).hasSize(1);
        // The script is fixed; every path goes in as an environment variable.
        assertThat(commands.get(0)).startsWith("powershell.exe", "-NoProfile").endsWith(Launcher.SHORTCUT_SCRIPT);
        assertThat(Launcher.SHORTCUT_SCRIPT).doesNotContain("Users", "\\");
        Map<String, String> vars = envs.get(0);
        assertThat(vars).containsEntry("MCP_LNK", lnk.toString())
                .containsEntry("MCP_TARGET", "C:\\Program Files\\Java\\jdk-21\\bin\\javaw.exe")
                .containsEntry("MCP_ICON", ico + ",0");
        assertThat(parseWindows(vars.get("MCP_ARGS"))).containsExactly("-Xmx64m", "-jar",
                "C:\\Users\\Ann Lee\\mysql-mcp-server.jar", "--ui", "--config",
                "C:\\Users\\Ann Lee\\.config\\mysql-mcp-server\\config.yaml");

        byte[] icon = Files.readAllBytes(ico);
        ByteBuffer b = ByteBuffer.wrap(icon).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(b.getShort(0)).isZero();
        assertThat(b.getShort(2)).isEqualTo((short) 1);
        int count = b.getShort(4);
        List<Integer> sizes = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int entry = 6 + 16 * i;
            int length = b.getInt(entry + 8);
            int offset = b.getInt(entry + 12);
            int width = Byte.toUnsignedInt(icon[entry]);
            BufferedImage image = image(Arrays.copyOfRange(icon, offset, offset + length));
            assertThat(image.getWidth()).isEqualTo(width == 0 ? 256 : width);
            sizes.add(image.getWidth());
        }
        assertThat(sizes).containsExactly(16, 32, 48, 256);

        l.uninstall();
        assertThat(lnk).doesNotExist();
        assertThat(ico).doesNotExist();
    }

    @Test
    void aShellFailureIsReported() {
        Launcher l = windows(windowsEnv(), 1, "Exception calling \"Save\"\nAccess is denied.\n");
        assertThatThrownBy(l::install).isInstanceOf(IOException.class).hasMessageContaining("Access is denied.");
    }

    @Test
    void windowsArgumentsSurviveTheCRuntime() {
        for (String arg : List.of("plain", "", "a b", "C:\\dir with space\\", "a\"b", "back\\\\\"quote",
                "C:\\no-space\\x.jar", "tab\there")) {
            assertThat(parseWindows(Launcher.windowsArg(arg))).as(arg).containsExactly(arg);
        }
        assertThat(Launcher.windowsArg("C:\\x\\y.jar")).isEqualTo("C:\\x\\y.jar");
        assertThat(Launcher.windowless("C:\\jdk\\bin\\JAVA.EXE")).isEqualTo("C:\\jdk\\bin\\javaw.exe");
        assertThat(Launcher.windowless("java")).isEqualTo("java");
    }

    /** How the Microsoft C runtime splits a command line into arguments. */
    private static List<String> parseWindows(String line) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < line.length()) {
            while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
                i++;
            }
            if (i >= line.length()) {
                break;
            }
            StringBuilder arg = new StringBuilder();
            boolean quoted = false;
            while (i < line.length() && (quoted || (line.charAt(i) != ' ' && line.charAt(i) != '\t'))) {
                int backslashes = 0;
                while (i < line.length() && line.charAt(i) == '\\') {
                    backslashes++;
                    i++;
                }
                if (i < line.length() && line.charAt(i) == '"') {
                    arg.append("\\".repeat(backslashes / 2));
                    if (backslashes % 2 == 1) {
                        arg.append('"');
                    } else {
                        quoted = !quoted;
                    }
                    i++;
                } else {
                    arg.append("\\".repeat(backslashes));
                    if (i < line.length() && (quoted || (line.charAt(i) != ' ' && line.charAt(i) != '\t'))) {
                        arg.append(line.charAt(i));
                        i++;
                    }
                }
            }
            out.add(arg.toString());
        }
        return out;
    }

    // ---------------------------------------------------------------- where there is none

    @Test
    void thereIsNoLauncherWithoutAJarOrOnOtherSystems() {
        Launcher noJar = new Launcher(Launcher.Os.LINUX, JAVA, ARGS, false, home, Map.of(), (c, e) -> null);
        assertThat(noJar.describe()).containsEntry("supported", false).containsEntry("installed", false);
        assertThat((String) noJar.describe().get("reason")).contains("jar");
        assertThatThrownBy(noJar::install).isInstanceOf(IOException.class);

        assertThat(Launcher.none().describe()).containsEntry("supported", false).containsEntry("where", null);
        assertThat(windows(Map.of(), 0, "").describe()).containsEntry("supported", false);
        assertThat(linux(Map.of(), JAVA, List.of("--config", "/a\nb")).describe()).containsEntry("supported", false);
    }

    @Test
    void systemsAreRecognisedByName() {
        assertThat(Launcher.os("Linux")).isEqualTo(Launcher.Os.LINUX);
        assertThat(Launcher.os("FreeBSD")).isEqualTo(Launcher.Os.LINUX);
        assertThat(Launcher.os("Mac OS X")).isEqualTo(Launcher.Os.MAC);
        assertThat(Launcher.os("Windows 11")).isEqualTo(Launcher.Os.WINDOWS);
        assertThat(Launcher.os("SunOS")).isEqualTo(Launcher.Os.OTHER);
    }

    // ---------------------------------------------------------------- the icon and the page

    @Test
    void theIconIsARoundedSquare() throws IOException {
        BufferedImage icon = image(AppIcon.png(64));
        assertThat(icon.getWidth()).isEqualTo(64);
        assertThat(icon.getRGB(0, 0) >>> 24).as("transparent corner").isZero();
        assertThat(icon.getRGB(8, 32) >>> 24).as("opaque background").isEqualTo(0xff);
        assertThat(icon.getRGB(18, 38) & 0xffffff).as("white outline").isEqualTo(0xffffff);
    }

    @Test
    void thePageAddsAndTakesOutTheLauncher() throws Exception {
        Path config = home.resolve("config.yaml");
        UiApi api = new UiApi(ConfigDocument.load(config), new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { }),
                new ClientSetup("java", "/x.jar", config, home.resolve("mcp.json")), linux());
        assertThat(shown(api)).containsEntry("installed", false);

        assertThat(api.launcher(Map.of("add", true))).containsEntry("installed", true);
        assertThat(shown(api)).containsEntry("installed", true);
        assertThat(api.launcher(Map.of("add", false))).containsEntry("installed", false);
        assertThatThrownBy(() -> api.launcher(Map.of())).isInstanceOf(UiApi.ApiException.class);
        assertThatThrownBy(() -> api.launcher(new LinkedHashMap<>(Map.of("add", "yes"))))
                .isInstanceOf(UiApi.ApiException.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> shown(UiApi api) {
        return (Map<String, Object>) api.state().get("launcher");
    }

    private static BufferedImage image(byte[] png) throws IOException {
        assertThat(Arrays.copyOf(png, 8)).isEqualTo(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        assertThat(image).isNotNull();
        return image;
    }
}
