package io.github.culinablaz.safersqlmcp.config;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The command that opens a tunnel to a database ({@code kubectl port-forward}, {@code ssh -L},
 * {@code cloud-sql-proxy} and the like). It is split into words the way a shell would split it,
 * but no shell runs it: no pipes, variables or {@code &&}. {@value #PORT} marks where the local
 * port goes; the server picks a free one.
 */
public final class TunnelCommand {

    public static final String PORT = "{port}";
    private static final int MAX_LENGTH = 1000;

    private final String text;
    private final List<String> words;

    private TunnelCommand(String text, List<String> words) {
        this.text = text;
        this.words = List.copyOf(words);
    }

    /**
     * Splits {@code text} into words: spaces separate them, and single or double quotes keep a word
     * together (backslashes are ordinary characters, so Windows paths work).
     *
     * @throws IllegalArgumentException with a message for the user when the command cannot be used
     */
    public static TunnelCommand parse(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("the tunnel command is empty");
        }
        String trimmed = text.strip();
        if (trimmed.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("the tunnel command is longer than " + MAX_LENGTH + " characters");
        }
        if (trimmed.chars().anyMatch(ch -> ch < 0x20 && ch != '\t')) {
            throw new IllegalArgumentException("the tunnel command must be one line");
        }
        List<String> words = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean inWord = false;
        char quote = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    word.append(ch);
                }
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
                inWord = true;
            } else if (ch == ' ' || ch == '\t') {
                if (inWord) {
                    words.add(word.toString());
                    word.setLength(0);
                    inWord = false;
                }
            } else {
                word.append(ch);
                inWord = true;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("a quote in the tunnel command is not closed");
        }
        if (inWord) {
            words.add(word.toString());
        }
        if (words.stream().noneMatch(w -> w.contains(PORT))) {
            throw new IllegalArgumentException("put " + PORT + " in the tunnel command where the local port goes, "
                    + "for example: kubectl port-forward svc/mysql " + PORT + ":3306");
        }
        return new TunnelCommand(trimmed, words);
    }

    /** The command as written. */
    public String text() {
        return text;
    }

    public List<String> words() {
        return words;
    }

    /** The program's name as written, for messages. */
    public String program() {
        return words.get(0);
    }

    /** The words to run, with the local port filled in and {@code ~/} expanded (also after {@code --flag=}). */
    public List<String> argv(int port) {
        List<String> argv = new ArrayList<>();
        for (String w : words) {
            String v = w.replace(PORT, Integer.toString(port));
            int eq = v.indexOf('=');
            if (v.equals("~") || v.startsWith("~/")) {
                v = Paths.expandHome(v).toString();
            } else if (v.startsWith("--") && eq > 0 && v.startsWith("~/", eq + 1)) {
                v = v.substring(0, eq + 1) + Paths.expandHome(v.substring(eq + 1)); // --kubeconfig=~/.kube/x
            }
            argv.add(v);
        }
        return argv;
    }

    @Override
    public String toString() {
        return text;
    }

    // ---------------------------------------------------------------- commands the agent suggests

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,252}");
    private static final Pattern CONTEXT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,252}");
    private static final Pattern RESOURCE = Pattern.compile("(?:[a-z][a-z.]*/)?[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?");
    private static final Pattern MAPPING = Pattern.compile("\\{port\\}:(\\d{1,5})");
    private static final Pattern DURATION = Pattern.compile("\\d{1,4}[smh]");
    private static final String HOST_RE = "(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?|\\[[0-9A-Fa-f:.]{2,45}\\])";
    private static final Pattern HOST = Pattern.compile(HOST_RE);
    private static final Pattern DESTINATION = Pattern.compile("(?:[A-Za-z0-9._-]{1,64}@)?" + HOST_RE);
    private static final Pattern JUMP = Pattern.compile("(?:(?:[A-Za-z0-9._-]{1,64}@)?" + HOST_RE + "(?::\\d{1,5})?,?){1,5}");
    private static final Pattern FORWARD = Pattern.compile("(?:(?:127\\.0\\.0\\.1|localhost):)?\\{port\\}:" + HOST_RE
            + ":\\d{1,5}");
    private static final Pattern PATH = Pattern.compile("~?[A-Za-z0-9._/\\\\:-]{1,512}");
    private static final Pattern NUMBER = Pattern.compile("\\d{1,5}");
    private static final Pattern INSTANCE = Pattern.compile("[a-z0-9][a-z0-9.:-]{0,200}:[a-z0-9-]{1,63}:[a-z0-9-]{1,98}");
    private static final Pattern ACCOUNT = Pattern.compile("[A-Za-z0-9._@-]{1,253}(?:,[A-Za-z0-9._@-]{1,253}){0,4}");
    private static final Pattern TARGET = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,252}");
    private static final Pattern REGION = Pattern.compile("[a-z]{2}(?:-[a-z]+)+-\\d");
    private static final Set<String> SSH_OPTIONS = Set.of("serveraliveinterval", "serveralivecountmax",
            "exitonforwardfailure", "connecttimeout", "identitiesonly", "user", "port");
    private static final Set<String> SSM_DOCUMENTS = Set.of("AWS-StartPortForwardingSessionToRemoteHost",
            "AWS-StartPortForwardingSession");

    /**
     * Checks a command the agent suggested. Only the usual shapes of four tools are accepted, with
     * the options a tunnel needs: {@code kubectl}/{@code oc port-forward}, {@code ssh -N -L},
     * {@code cloud-sql-proxy} and {@code aws ssm start-session}. Options that could run other
     * programs, read another config, or listen beyond this computer are refused. The user still
     * reads the command and ticks a box before it runs; they can type any other command themselves.
     *
     * @throws IllegalArgumentException saying what is not allowed
     */
    public void checkSuggested() {
        String program = words.get(0);
        if (program.contains("/") || program.contains("\\")) {
            throw refuse("name the program without a path (" + program + ")");
        }
        String tool = program.toLowerCase(Locale.ROOT).replaceFirst("\\.exe$", "");
        switch (tool) {
            case "kubectl", "oc" -> checkPortForward();
            case "ssh" -> checkSsh();
            case "cloud-sql-proxy" -> checkCloudSqlProxy();
            case "aws" -> checkSsm();
            default -> throw refuse(program + " is not one of them");
        }
    }

    private static IllegalArgumentException refuse(String why) {
        return new IllegalArgumentException("A suggested tunnel can only be kubectl or oc port-forward, ssh -N -L, "
                + "cloud-sql-proxy or aws ssm start-session, with the usual options: " + why + ". The user can type "
                + "any other command in the setup page.");
    }

    /** Reads a value given as {@code --flag value} or {@code --flag=value}; {@code null} if this word is another. */
    private String value(List<String> w, int[] i, String flag, Pattern pattern) {
        String word = w.get(i[0]);
        String v;
        if (word.equals(flag)) {
            if (i[0] + 1 >= w.size()) {
                throw refuse(flag + " needs a value");
            }
            v = w.get(++i[0]);
        } else if (flag.startsWith("--") && word.startsWith(flag + "=")) {
            v = word.substring(flag.length() + 1);
        } else if (!flag.startsWith("--") && word.startsWith(flag) && word.length() > flag.length()) {
            v = word.substring(flag.length()); // -Lspec, -p22
        } else {
            return null;
        }
        if (!pattern.matcher(v).matches()) {
            throw refuse("the value of " + flag + " is not allowed (" + v + ")");
        }
        return v;
    }

    /**
     * {@code kubectl [flags] port-forward [flags] RESOURCE {port}:REMOTE}. kubectl takes its global
     * flags before or after the subcommand. {@code --kubeconfig} may name a file in {@code ~/.kube}
     * only: a kubeconfig can run programs (exec credential plugins), and that folder is where
     * kubectl looks anyway.
     */
    private void checkPortForward() {
        boolean subcommand = false;
        boolean kubeconfig = false;
        String resource = null;
        String mapping = null;
        int[] i = {1};
        for (; i[0] < words.size(); i[0]++) {
            String w = words.get(i[0]);
            if (value(words, i, "-n", NAME) != null || value(words, i, "--namespace", NAME) != null
                    || value(words, i, "--context", CONTEXT) != null
                    || value(words, i, "--pod-running-timeout", DURATION) != null) {
                continue;
            }
            String file = value(words, i, "--kubeconfig", PATH);
            if (file != null) {
                if (kubeconfig) {
                    throw refuse("one --kubeconfig only");
                }
                checkKubeconfig(file);
                kubeconfig = true;
                continue;
            }
            if (w.startsWith("-")) {
                throw refuse("the option " + w + " is not allowed");
            }
            if (!subcommand) {
                if (!w.equals("port-forward")) {
                    throw refuse("only " + words.get(0) + " port-forward");
                }
                subcommand = true;
            } else if (MAPPING.matcher(w).matches() && mapping == null) {
                port(MAPPING.matcher(w).replaceAll("$1"));
                mapping = w;
            } else if (RESOURCE.matcher(w).matches() && resource == null) {
                resource = w;
            } else {
                throw refuse("unexpected word " + w);
            }
        }
        if (!subcommand) {
            throw refuse("only " + words.get(0) + " port-forward");
        }
        if (resource == null || mapping == null) {
            throw refuse("port-forward needs a resource and " + PORT + ":<remote port>");
        }
    }

    private static void checkKubeconfig(String file) {
        Path kube = Paths.home().resolve(".kube").toAbsolutePath().normalize();
        Path path;
        try {
            path = Paths.expandHome(file);
        } catch (InvalidPathException e) {
            throw refuse("--kubeconfig is not a valid path (" + file + ")");
        }
        path = path.isAbsolute() ? path.normalize() : null;
        if (path == null || !path.startsWith(kube) || path.equals(kube)) {
            throw refuse("--kubeconfig must name a file in ~/.kube (" + file + ")");
        }
    }

    private void checkSsh() {
        boolean noCommand = false;
        String forward = null;
        String destination = null;
        int[] i = {1};
        for (; i[0] < words.size(); i[0]++) {
            String w = words.get(i[0]);
            if (destination != null) {
                throw refuse("ssh may not run a remote command (" + w + ")");
            }
            String spec = value(words, i, "-L", FORWARD);
            if (spec != null) {
                if (forward != null) {
                    throw refuse("one -L only");
                }
                forward = spec;
                continue;
            }
            if (value(words, i, "-p", NUMBER) != null || value(words, i, "-l", NAME) != null
                    || value(words, i, "-i", PATH) != null || value(words, i, "-J", JUMP) != null) {
                continue;
            }
            String option = value(words, i, "-o", Pattern.compile("[A-Za-z]{1,40}=[A-Za-z0-9._-]{1,64}"));
            if (option != null) {
                if (!SSH_OPTIONS.contains(option.substring(0, option.indexOf('=')).toLowerCase(Locale.ROOT))) {
                    throw refuse("the ssh option " + option + " is not allowed");
                }
                continue;
            }
            if (w.matches("-[NTCq46]+")) {
                noCommand |= w.contains("N");
                continue;
            }
            if (w.startsWith("-")) {
                throw refuse("the option " + w + " is not allowed");
            }
            if (!DESTINATION.matcher(w).matches()) {
                throw refuse("unexpected word " + w);
            }
            destination = w;
        }
        if (!noCommand || forward == null || destination == null) {
            throw refuse("ssh needs -N, one -L " + PORT + ":<host>:<port> and the host to connect to");
        }
    }

    private void checkCloudSqlProxy() {
        String instance = null;
        boolean port = false;
        int[] i = {1};
        for (; i[0] < words.size(); i[0]++) {
            String w = words.get(i[0]);
            if (value(words, i, "--port", Pattern.compile("\\{port\\}")) != null
                    || value(words, i, "-p", Pattern.compile("\\{port\\}")) != null) {
                port = true;
                continue;
            }
            if (value(words, i, "--credentials-file", PATH) != null
                    || value(words, i, "--impersonate-service-account", ACCOUNT) != null) {
                continue;
            }
            if (Set.of("--private-ip", "--psc", "--auto-iam-authn", "--quiet").contains(w)) {
                continue;
            }
            if (w.startsWith("-")) {
                throw refuse("the option " + w + " is not allowed");
            }
            if (instance != null || !INSTANCE.matcher(w).matches()) {
                throw refuse("unexpected word " + w);
            }
            instance = w;
        }
        if (instance == null || !port) {
            throw refuse("cloud-sql-proxy needs one instance (project:region:instance) and --port " + PORT);
        }
    }

    private void checkSsm() {
        if (words.size() < 3 || !words.get(1).equals("ssm") || !words.get(2).equals("start-session")) {
            throw refuse("only aws ssm start-session");
        }
        Map<String, String> flags = new LinkedHashMap<>();
        int[] i = {3};
        for (; i[0] < words.size(); i[0]++) {
            String w = words.get(i[0]);
            String v;
            if ((v = value(words, i, "--target", TARGET)) != null) {
                flags.put("target", v);
            } else if ((v = value(words, i, "--document-name", Pattern.compile("[A-Za-z-]{1,64}"))) != null) {
                if (!SSM_DOCUMENTS.contains(v)) {
                    throw refuse("the SSM document " + v + " is not a port forwarding one");
                }
                flags.put("document", v);
            } else if ((v = value(words, i, "--parameters", Pattern.compile("[^\\n]{1,600}"))) != null) {
                flags.put("parameters", v);
            } else if (value(words, i, "--region", REGION) != null || value(words, i, "--profile", NAME) != null) {
                continue;
            } else {
                throw refuse(w.startsWith("-") ? "the option " + w + " is not allowed" : "unexpected word " + w);
            }
        }
        if (!flags.keySet().containsAll(List.of("target", "document", "parameters"))) {
            throw refuse("aws ssm start-session needs --target, --document-name and --parameters");
        }
        Map<String, String> parameters = ssmParameters(flags.get("parameters"));
        boolean remoteHost = flags.get("document").endsWith("ToRemoteHost");
        Set<String> expected = remoteHost ? Set.of("host", "portNumber", "localPortNumber")
                : Set.of("portNumber", "localPortNumber");
        if (!parameters.keySet().equals(expected) || !PORT.equals(parameters.get("localPortNumber"))) {
            throw refuse("--parameters must give " + String.join(", ", expected) + ", with localPortNumber " + PORT);
        }
        port(parameters.get("portNumber"));
        if (remoteHost && !HOST.matcher(parameters.get("host")).matches()) {
            throw refuse("the host parameter is not allowed (" + parameters.get("host") + ")");
        }
    }

    /** {@code host=db,portNumber=3306,localPortNumber={port}} or the same as JSON with one-item lists. */
    private static Map<String, String> ssmParameters(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text.startsWith("{")) {
            JsonNode node;
            try {
                node = JsonMapper.shared().readTree(text);
            } catch (RuntimeException e) {
                throw refuse("--parameters is not valid JSON");
            }
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                JsonNode v = e.getValue();
                if (v.isArray() && v.size() == 1 && v.get(0).isString()) {
                    out.put(e.getKey(), v.get(0).asString());
                } else if (v.isString()) {
                    out.put(e.getKey(), v.asString());
                } else {
                    throw refuse("--parameters values must be single strings");
                }
            }
            return out;
        }
        for (String pair : text.split(",")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                throw refuse("--parameters must be key=value pairs");
            }
            out.put(pair.substring(0, eq), pair.substring(eq + 1).replace("\"", ""));
        }
        return out;
    }

    private static void port(String value) {
        int port;
        try {
            port = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw refuse("the remote port is not a number (" + value + ")");
        }
        if (port < 1 || port > 65535) {
            throw refuse("the remote port is out of range (" + value + ")");
        }
    }
}
