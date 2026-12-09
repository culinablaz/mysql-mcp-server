package io.github.culinablaz.mysqlmcp.config;

import java.util.ArrayList;
import java.util.List;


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
}
