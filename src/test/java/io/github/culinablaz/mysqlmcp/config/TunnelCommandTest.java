package io.github.culinablaz.mysqlmcp.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

class TunnelCommandTest {

    @Test
    void splitsWordsLikeAShellWithoutRunningOne() {
        TunnelCommand c = TunnelCommand.parse("  kubectl port-forward -n 'my ns' \"svc/mysql\" {port}:3306 ");
        assertEquals("kubectl port-forward -n 'my ns' \"svc/mysql\" {port}:3306", c.text());
        assertEquals(List.of("kubectl", "port-forward", "-n", "my ns", "svc/mysql", "41000:3306"), c.argv(41000));
    }

    @Test
    void shellCharactersAreOrdinaryWords() {
        TunnelCommand c = TunnelCommand.parse("ssh -N -L {port}:db:3306 host && rm -rf ~ | cat $HOME;");
        assertEquals(List.of("ssh", "-N", "-L", "1:db:3306", "host", "&&", "rm", "-rf", System.getProperty("user.home"),
                "|", "cat", "$HOME;"), c.argv(1));
    }

    @Test
    void backslashesStayForWindowsPaths() {
        TunnelCommand c = TunnelCommand.parse("\"C:\\Program Files\\kubectl.exe\" port-forward svc/m {port}:3306");
        assertEquals("C:\\Program Files\\kubectl.exe", c.program());
    }

    @Test
    void expandsHomeAtTheStartOfAWord() {
        List<String> argv = TunnelCommand.parse("~/bin/proxy --port {port} --key ~/.k").argv(5);
        assertTrue(argv.get(0).startsWith(System.getProperty("user.home")), argv.get(0));
        assertEquals("5", argv.get(2));
        assertTrue(argv.get(4).startsWith(System.getProperty("user.home")), argv.get(4));
    }

    @Test
    void refusesUnusableCommands() {
        assertThrows(IllegalArgumentException.class, () -> TunnelCommand.parse(" "));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> TunnelCommand.parse("kubectl port-forward svc/mysql 3306:3306")).getMessage().contains("{port}"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> TunnelCommand.parse("ssh -N -L '{port}:db:3306 host")).getMessage().contains("quote"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> TunnelCommand.parse("ssh -N -L {port}:db:3306 host\nrm -rf ~")).getMessage().contains("one line"));
        assertThrows(IllegalArgumentException.class, () -> TunnelCommand.parse("x {port} " + "a".repeat(1000)));
    }

    @Test
    void aHomeFolderAfterAnEqualsSignIsExpandedToo() {
        String home = System.getProperty("user.home");
        TunnelCommand c = TunnelCommand.parse("kubectl --kubeconfig=~/.kube/x.yaml port-forward svc/m {port}:3306");
        assertEquals("--kubeconfig=" + Path.of(home, ".kube/x.yaml"), c.argv(41000).get(1));
        assertEquals("--context=~x", TunnelCommand.parse("kubectl --context=~x port-forward svc/m {port}:3306")
                .argv(1).get(1));
    }
}
