package io.github.culinablaz.mysqlmcp.app;

/**
 * Command-line flags.
 *
 * @param config path given with {@code --config}, or {@code null} for the default location
 * @param version print the version and exit
 * @param help print usage and exit
 * @param check validate the config, connect to every profile, report, and exit
 * @param ui start the local setup UI instead of the MCP server
 * @param uiPort port for the setup UI (0 picks a free one)
 * @param openBrowser whether {@code --ui} opens the browser
 */
public record CliArgs(String config, boolean version, boolean help, boolean check, boolean ui, int uiPort,
        boolean openBrowser) {

    public CliArgs(String config, boolean version, boolean help, boolean check) {
        this(config, version, help, check, false, 0, true);
    }

    public static final String USAGE = """
            Usage: java -jar mysql-mcp-server.jar [--config <file>] [--check | --ui] [--version] [--help]

            Runs an MCP server on stdin/stdout that gives MCP clients guarded access to MySQL and MariaDB.

              --config <file>  Connection profiles (default: ~/.config/mysql-mcp-server/config.yaml,
                               or $XDG_CONFIG_HOME/mysql-mcp-server/config.yaml)
              --check          Load the config, resolve secrets, connect to every profile, check its
                               grants, print a report to stderr and exit (0 = all good)
              --ui             Open the local setup UI in your browser to manage connections and
                               passwords (127.0.0.1 only; stops when you close it)
              --ui-port <n>    Port for --ui (default: a free one)
              --no-browser     With --ui, only print the link
              --version        Print the version and exit
              --help           Print this help and exit
            """;

    public static CliArgs parse(String[] args) {
        String config = null;
        boolean version = false;
        boolean help = false;
        boolean check = false;
        boolean ui = false;
        int uiPort = 0;
        boolean openBrowser = true;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--version", "-V" -> version = true;
                case "--help", "-h" -> help = true;
                case "--check" -> check = true;
                case "--ui" -> ui = true;
                case "--no-browser" -> openBrowser = false;
                case "--ui-port" -> {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("--ui-port needs a port number");
                    }
                    try {
                        uiPort = Integer.parseInt(args[++i]);
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("--ui-port needs a port number");
                    }
                    if (uiPort < 0 || uiPort > 65535) {
                        throw new IllegalArgumentException("--ui-port must be between 0 and 65535");
                    }
                }
                case "--config", "-c" -> {
                    if (i + 1 >= args.length || args[i + 1].isBlank()) {
                        throw new IllegalArgumentException("--config needs a file path");
                    }
                    config = args[++i];
                }
                default -> {
                    if (a.startsWith("--config=")) {
                        config = a.substring("--config=".length());
                        if (config.isBlank()) {
                            throw new IllegalArgumentException("--config needs a file path");
                        }
                    } else {
                        throw new IllegalArgumentException("unknown argument: " + a);
                    }
                }
            }
        }
        if (ui && check) {
            throw new IllegalArgumentException("use either --ui or --check");
        }
        return new CliArgs(config, version, help, check, ui, uiPort, openBrowser);
    }
}
