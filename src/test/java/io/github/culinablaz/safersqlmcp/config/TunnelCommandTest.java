package io.github.culinablaz.safersqlmcp.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TunnelCommandTest {

    @Test
    void splitsWordsLikeAShellWithoutRunningOne() {
        TunnelCommand c = TunnelCommand.parse("  kubectl port-forward -n 'my ns' \"svc/mysql\" {port}:3306 ");
        assertEquals(List.of("kubectl", "port-forward", "-n", "my ns", "svc/mysql", "{port}:3306"), c.words());
        assertEquals("kubectl port-forward -n 'my ns' \"svc/mysql\" {port}:3306", c.text());
        assertEquals(List.of("kubectl", "port-forward", "-n", "my ns", "svc/mysql", "41000:3306"), c.argv(41000));
    }

    @Test
    void shellCharactersAreOrdinaryWords() {
        TunnelCommand c = TunnelCommand.parse("ssh -N -L {port}:db:3306 host && rm -rf ~ | cat $HOME;");
        assertEquals(List.of("ssh", "-N", "-L", "{port}:db:3306", "host", "&&", "rm", "-rf", "~", "|", "cat",
                "$HOME;"), c.words());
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

    @ParameterizedTest
    @ValueSource(strings = {
        "kubectl port-forward svc/mysql {port}:3306",
        "kubectl port-forward -n db --context prod-eu svc/mysql-replica {port}:3306",
        "kubectl port-forward --namespace=db pod/mysql-0 {port}:3306",
        "kubectl.exe port-forward --namespace=db deployment/mysql {port}:3306 --pod-running-timeout=2m",
        "oc port-forward -n db mysql-0 {port}:3306",
        "kubectl port-forward --context arn:aws:eks:eu-west-1:123456789012:cluster/prod svc/mysql {port}:3306",
        // kubectl takes its global flags before the subcommand too; a kubeconfig in ~/.kube is fine.
        "kubectl --kubeconfig ~/.kube/staging-cluster.yaml -n db-proxy port-forward statefulset/staging-app-pxc-haproxy {port}:3307",
        "kubectl --kubeconfig=~/.kube/config port-forward -n db sts/mysql {port}:3306",
        "kubectl -n db port-forward --kubeconfig ~/.kube/clusters/eu.yaml svc/mysql {port}:3306",
        "ssh -N -L {port}:db.internal:3306 bastion",
        "ssh -NT -L 127.0.0.1:{port}:10.0.0.5:3306 -p 2222 -i ~/.ssh/id_ed25519 deploy@bastion.example.com",
        "ssh -N -o ServerAliveInterval=30 -o ExitOnForwardFailure=yes -J jump@gw.example.com -L{port}:db:3306 me@host",
        "cloud-sql-proxy --port {port} my-project:europe-west1:orders",
        "cloud-sql-proxy my-project:europe-west1:orders --port={port} --private-ip --auto-iam-authn",
        "cloud-sql-proxy -p {port} --credentials-file ~/keys/sa.json example.com:proj:us-central1:db",
        "aws ssm start-session --target i-0123456789abcdef0 --document-name AWS-StartPortForwardingSessionToRemoteHost"
                + " --parameters host=db.cluster-x.eu-west-1.rds.amazonaws.com,portNumber=3306,localPortNumber={port}"
                + " --region eu-west-1 --profile prod",
        "aws ssm start-session --target i-0123456789abcdef0 --document-name AWS-StartPortForwardingSession"
                + " --parameters '{\"portNumber\":[\"3306\"],\"localPortNumber\":[\"{port}\"]}'",
    })
    void acceptsTheUsualTunnels(String command) {
        TunnelCommand.parse(command).checkSuggested();
    }

    @Test
    void aKubeconfigCanBeAFullPathInTheHomeKubeFolder() {
        String home = System.getProperty("user.home");
        TunnelCommand.parse("kubectl --kubeconfig " + home + "/.kube/staging.yaml port-forward svc/mysql {port}:3306")
                .checkSuggested();
        assertThrows(IllegalArgumentException.class, () -> TunnelCommand.parse("kubectl --kubeconfig " + home
                + "/.kube-other/x.yaml port-forward svc/mysql {port}:3306").checkSuggested());
    }

    @Test
    void aHomeFolderAfterAnEqualsSignIsExpandedToo() {
        String home = System.getProperty("user.home");
        TunnelCommand c = TunnelCommand.parse("kubectl --kubeconfig=~/.kube/x.yaml port-forward svc/m {port}:3306");
        assertEquals("--kubeconfig=" + Path.of(home, ".kube/x.yaml"), c.argv(41000).get(1));
        assertEquals("--context=~x", TunnelCommand.parse("kubectl --context=~x port-forward svc/m {port}:3306")
                .argv(1).get(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // Other programs, or a path that could be anything.
        "sh -c 'nc -l {port}'",
        "bash -c kubectl port-forward svc/m {port}:3306",
        "/tmp/kubectl port-forward svc/mysql {port}:3306",
        "./kubectl port-forward svc/mysql {port}:3306",
        "C:\\tools\\kubectl.exe port-forward svc/mysql {port}:3306",
        "python3 -m http.server {port}",
        "socat TCP-LISTEN:{port} TCP:db:3306",
        // kubectl: other subcommands, another config, listening beyond this computer.
        "kubectl exec -it mysql-0 -- sh {port}",
        "kubectl port-forward --kubeconfig /tmp/evil svc/mysql {port}:3306",
        "kubectl port-forward --address 0.0.0.0 svc/mysql {port}:3306",
        "kubectl port-forward svc/mysql {port}:3306 {port}:3307",
        "kubectl port-forward svc/mysql svc/other {port}:3306",
        "kubectl port-forward svc/mysql 3306:3306 {port}",
        "kubectl port-forward svc/mysql {port}:99999",
        "kubectl port-forward -n --kubeconfig=x svc/mysql {port}:3306",
        "kubectl port-forward --server https://evil svc/mysql {port}:3306",
        "kubectl port-forward --token abc svc/mysql {port}:3306",
        "kubectl --kubeconfig /tmp/evil port-forward svc/mysql {port}:3306",
        "kubectl --kubeconfig ~/.kube/../.ssh/config port-forward svc/mysql {port}:3306",
        "kubectl --kubeconfig ~/other/kube.yaml port-forward svc/mysql {port}:3306",
        "kubectl --kubeconfig kube.yaml port-forward svc/mysql {port}:3306",
        "kubectl --kubeconfig ~/.kube port-forward svc/mysql {port}:3306",
        "kubectl --kubeconfig ~/.kube/a --kubeconfig ~/.kube/b port-forward svc/mysql {port}:3306",
        "kubectl -n db svc/mysql {port}:3306",
        "kubectl -n db get port-forward svc/mysql {port}:3306",
        "kubectl --server https://evil port-forward svc/mysql {port}:3306",
        // ssh: commands, other forwards, config, background.
        "ssh -N -L {port}:db:3306 bastion rm -rf ~",
        "ssh -L {port}:db:3306 bastion",
        "ssh -N -L {port}:db:3306 -o ProxyCommand=nc bastion",
        "ssh -N -L {port}:db:3306 -oLocalCommand=touch bastion",
        "ssh -N -L {port}:db:3306 -o PermitLocalCommand=yes bastion",
        "ssh -N -F /tmp/evil_config -L {port}:db:3306 bastion",
        "ssh -N -L {port}:db:3306 -R 9000:localhost:22 bastion",
        "ssh -N -L {port}:db:3306 -D 1080 bastion",
        "ssh -N -L 0.0.0.0:{port}:db:3306 bastion",
        "ssh -N -g -L {port}:db:3306 bastion",
        "ssh -fN -L {port}:db:3306 bastion",
        "ssh -N -L {port}:db:3306 -L {port}:db2:3306 bastion",
        "ssh -N -L {port}:db:3306 -oProxyJump=x bastion",
        "ssh -N -L {port}:db:3306 'bastion;id'",
        "ssh -N -L {port}:db:3306 -- -oProxyCommand=x",
        // cloud-sql-proxy: listening elsewhere, other options.
        "cloud-sql-proxy --address 0.0.0.0 --port {port} p:r:i",
        "cloud-sql-proxy --port {port} p:r:i p:r:j",
        "cloud-sql-proxy --port 3306 p:r:i {port}",
        "cloud-sql-proxy --port {port} --fuse /tmp p:r:i",
        // aws: other services, interactive sessions, other endpoints.
        "aws s3 cp s3://bucket/x /tmp {port}",
        "aws ssm start-session --target i-1 --document-name AWS-StartInteractiveCommand --parameters command=id,localPortNumber={port}",
        "aws ssm start-session --target i-1 --document-name AWS-StartPortForwardingSession --parameters portNumber=3306,localPortNumber={port} --endpoint-url https://evil",
        "aws ssm start-session --target i-1 --document-name AWS-StartPortForwardingSession --parameters portNumber=3306,localPortNumber=13306 {port}",
        "aws ssm start-session --target i-1 --document-name AWS-StartPortForwardingSession --parameters portNumber=3306,localPortNumber={port},command=id",
        "aws ssm start-session --target i-1 --document-name AWS-StartPortForwardingSessionToRemoteHost --parameters 'host=a b,portNumber=3306,localPortNumber={port}'",
        "aws ssm start-session --target i-1 --document-name AWS-StartPortForwardingSession --parameters '{\"portNumber\":[\"3306\",\"3307\"],\"localPortNumber\":[\"{port}\"]}'",
    })
    void refusesOtherCommandsTheAgentSuggests(String command) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TunnelCommand.parse(command).checkSuggested(), command);
        assertTrue(e.getMessage().startsWith("A suggested tunnel can only be"), e.getMessage());
        assertTrue(e.getMessage().contains("The user can type any other command"), e.getMessage());
    }
}
