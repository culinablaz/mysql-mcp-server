package io.github.culinablaz.mysqlmcp.app;

/**
 * Command-line arguments.
 *
 * @param config path given with {@code --config}, or {@code null} for the default location
 * @param version print the version and exit
 * @param help print usage and exit
 * @param check validate the config, connect to every profile, report, and exit
 * @param ui {@code setup} (or {@code --ui}): start the local setup UI instead of the MCP server
 * @param serve {@code serve}: run the MCP server even in a terminal
 * @param uiPort port for the setup UI (0 picks a free one)
 * @param openBrowser whether the setup UI opens the browser
 */
public record CliArgs(String config, boolean version, boolean help, boolean check, boolean ui, boolean serve,
        int uiPort, boolean openBrowser) {

    public CliArgs(String config, boolean version, boolean help, boolean check) {
        this(config, version, help, check, false, false, 0, true);
    }

    public static final String USAGE = """
            Usage: mysql-mcp-server [setup | serve] [--config <file>] [--check] [--version] [--help]

            Gives AI agents (MCP clients) guarded access to MySQL, MariaDB and PostgreSQL.

              setup            Open the setup page in your browser to manage connections, passwords
                               and editors (127.0.0.1 only; stops when you close its window). With no
                               command, running it in a terminal does this. --ui does the same.
              serve            Run the MCP server on stdin/stdout. Editors run this. With no command,
                               it is what happens when stdin and stdout are not a terminal.
              --config <file>  Connection profiles (default: ~/.config/mysql-mcp-server/config.yaml,
                               or $XDG_CONFIG_HOME/mysql-mcp-server/config.yaml)
              --check          Load the config, resolve secrets, connect to every profile, check its
                               grants, print a report to stderr and exit (0 = all good)
              --ui-port <n>    Port for the setup page (default: a free one)
              --no-browser     With setup, only print the link
              --version        Print the version and exit
              --help           Print this help and exit
            """;

    /**
     * Whether to open the setup page: asked for, or no command was given and a person runs it in a
     * terminal (an editor runs it with pipes).
     */
    public boolean setup(boolean terminal) {
        return ui || (terminal && !serve && !check && !version && !help);
    }

    public static CliArgs parse(String[] args) {
        String config = null;
        boolean version = false;
        boolean help = false;
        boolean check = false;
        boolean ui = false;
        boolean serve = false;
        int uiPort = 0;
        boolean openBrowser = true;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--version", "-V" -> version = true;
                case "--help", "-h" -> help = true;
                case "--check" -> check = true;
                case "setup", "--ui" -> ui = true;
                case "serve" -> serve = true;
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
        if (ui && serve) {
            throw new IllegalArgumentException("use either setup or serve");
        }
        if (ui && check) {
            throw new IllegalArgumentException("use either setup or --check");
        }
        if (serve && check) {
            throw new IllegalArgumentException("use either serve or --check");
        }
        return new CliArgs(config, version, help, check, ui, serve, uiPort, openBrowser);
    }
}
