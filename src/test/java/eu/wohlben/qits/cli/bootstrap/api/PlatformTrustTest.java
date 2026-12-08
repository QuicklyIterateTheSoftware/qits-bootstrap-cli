package eu.wohlben.qits.cli.bootstrap.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>The run trusts the platform CA once it is told it, and only then</b> (qits-3273). A server
 * holding a certificate signed by a throwaway CA is refused by the JVM's roots, accepted after
 * {@link PlatformTrust#add}, and still refused under a name the certificate does not carry.
 */
class PlatformTrustTest {

    private static final char[] PASS = "changeit".toCharArray();

    @TempDir
    Path temp;

    @AfterEach
    void forget() {
        PlatformTrust.reset();
    }

    @Test
    void aCertificateFromThePlatformCaIsTrustedOnlyAfterTheAnchorIsAdded() throws Exception {
        String caPem = issue();
        HttpsServer server = serve(temp.resolve("leaf.p12"));
        try {
            int port = server.getAddress().getPort();
            URI byName = URI.create("https://localhost:" + port + "/");

            assertThat(PlatformTrust.anchors()).isEmpty();
            assertThatThrownBy(() -> get(byName)).isInstanceOf(IOException.class);

            PlatformTrust.add(caPem);

            assertThat(PlatformTrust.anchors()).isEqualTo(caPem);
            assertThat(PlatformTrust.parseCount(caPem)).isEqualTo(1);
            assertThat(get(byName)).isEqualTo(204);
            // The host name is still checked: the certificate names localhost alone.
            assertThatThrownBy(() -> get(URI.create("https://127.0.0.1:" + port + "/")))
                    .isInstanceOf(IOException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aBundleWithNoCertificateIsRefusedAndBlankChangesNothing() {
        PlatformTrust.add("");
        PlatformTrust.add(null);
        assertThat(PlatformTrust.anchors()).isEmpty();
        assertThatThrownBy(() -> PlatformTrust.add("no certificate here"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(PlatformTrust.anchors()).isEmpty();
    }

    private static int get(URI uri) throws Exception {
        HttpClient client = HttpClient.newBuilder().sslContext(PlatformTrust.context()).build();
        return client.send(HttpRequest.newBuilder(uri).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** A CA and a localhost certificate it signs, with keytool; returns the CA's PEM. */
    private String issue() throws Exception {
        Path ca = temp.resolve("ca.p12");
        Path leaf = temp.resolve("leaf.p12");
        keytool("-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=qits test platform CA", "-ext", "bc:c", "-validity", "2",
                "-keystore", ca.toString());
        keytool("-genkeypair", "-alias", "leaf", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=localhost", "-validity", "2", "-keystore", leaf.toString());
        keytool("-certreq", "-alias", "leaf", "-keystore", leaf.toString(),
                "-file", temp.resolve("leaf.csr").toString());
        keytool("-gencert", "-alias", "ca", "-keystore", ca.toString(), "-rfc",
                "-infile", temp.resolve("leaf.csr").toString(),
                "-outfile", temp.resolve("leaf.crt").toString(), "-ext", "san=dns:localhost");
        keytool("-exportcert", "-alias", "ca", "-keystore", ca.toString(), "-rfc",
                "-file", temp.resolve("ca.pem").toString());
        keytool("-importcert", "-noprompt", "-alias", "ca", "-keystore", leaf.toString(),
                "-file", temp.resolve("ca.pem").toString());
        keytool("-importcert", "-alias", "leaf", "-keystore", leaf.toString(),
                "-file", temp.resolve("leaf.crt").toString());
        return Files.readString(temp.resolve("ca.pem"), StandardCharsets.US_ASCII);
    }

    private static void keytool(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(List.of(args));
        command.addAll(List.of("-storetype", "PKCS12", "-storepass", "changeit"));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try (InputStream out = process.getInputStream()) {
            output = new String(out.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(process.waitFor()).as("keytool %s: %s", args[0], output).isZero();
    }

    private static HttpsServer serve(Path keystore) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            store.load(in, PASS);
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASS);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        return server;
    }
}
