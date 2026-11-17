package io.github.culinablaz.mysqlmcp.app;

/**
 * Command-line flags.
 *
 * @param config path given with {@code --config}, or {@code null} for the default location
 * @param version print the version and exit
 * @param help print usage and exit
 * @param check validate the config, connect to every profile, report, and exit
 */
public record CliArgs(String config, boolean version, boolean help, boolean check) {

    public static final String USAGE = """
            Usage: java -jar mysql-mcp-server.jar [--config <file>] [--check] [--version] [--help]

            Runs an MCP server on stdin/stdout that gives MCP clients guarded access to MySQL.

              --config <file>  Connection profiles (default: ~/.config/mysql-mcp-server/config.yaml,
                               or $XDG_CONFIG_HOME/mysql-mcp-server/config.yaml)
              --check          Load the config, resolve secrets, connect to every profile, check its
                               grants, print a report to stderr and exit (0 = all good)
              --version        Print the version and exit
              --help           Print this help and exit
            """;

    public static CliArgs parse(String[] args) {
        String config = null;
        boolean version = false;
        boolean help = false;
        boolean check = false;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--version", "-V" -> version = true;
                case "--help", "-h" -> help = true;
                case "--check" -> check = true;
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
        return new CliArgs(config, version, help, check);
    }
}
