package eu.wohlben.qits.cli.bootstrap.api;

import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * <b>What this run trusts over TLS: the JVM's public roots, and the platform CA once known</b>
 * (qits-3273).
 * <p>
 * qits-certificates serves a TEMPORARY certificate signed by the platform CA until the Let's
 * Encrypt one exists. Every platform service and the CLI trust that CA, so this run does too: a
 * certificate passes when it chains to a public root OR to one of the anchors
 * {@code docker-anchor} read from qits-certificates. The host name is checked either way.
 * <p>
 * Process-wide on purpose: one run, one platform, and every {@link Http} client is built per call.
 * Before {@link #add} there are no anchors and the JVM's defaults apply unchanged.
 */
public final class PlatformTrust {

    /** The environment variable a probe helper reads the anchors from (see {@link HttpProbe}). */
    public static final String ANCHORS_ENV = "QITS_PLATFORM_ANCHORS";

    private static volatile String anchorsPem = "";
    private static volatile SSLContext context;

    private PlatformTrust() {
    }

    /** Trusts every certificate in this PEM bundle besides the JVM's roots. Blank changes nothing. */
    public static synchronized void add(String pem) {
        if (pem == null || pem.isBlank() || pem.equals(anchorsPem)) {
            return;
        }
        List<X509Certificate> anchors = parse(pem);
        if (anchors.isEmpty()) {
            throw new IllegalArgumentException("the platform CA bundle holds no certificate");
        }
        context = build(anchors);
        anchorsPem = pem;
    }

    /** The anchors' PEM, or empty before {@link #add}. */
    public static String anchors() {
        return anchorsPem;
    }

    /** Forgets the anchors. For tests: the trust is process-wide. */
    public static synchronized void reset() {
        anchorsPem = "";
        context = null;
    }

    /** The context every {@link Http} client uses: the JVM default until anchors are added. */
    public static SSLContext context() {
        SSLContext built = context;
        if (built != null) {
            return built;
        }
        try {
            return SSLContext.getDefault();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("the JVM has no default TLS context", e);
        }
    }

    /** How many certificates a PEM bundle holds. */
    public static int parseCount(String pem) {
        return parse(pem).size();
    }

    static List<X509Certificate> parse(String pem) {
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            Collection<? extends java.security.cert.Certificate> read = factory
                    .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
            List<X509Certificate> certificates = new ArrayList<>();
            for (java.security.cert.Certificate certificate : read) {
                certificates.add((X509Certificate) certificate);
            }
            return certificates;
        } catch (CertificateException e) {
            throw new IllegalArgumentException("the platform CA bundle is not PEM: " + e.getMessage(), e);
        }
    }

    private static SSLContext build(List<X509Certificate> anchors) {
        try {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            for (int i = 0; i < anchors.size(); i++) {
                store.setCertificateEntry("qits-platform-ca-" + i, anchors.get(i));
            }
            X509ExtendedTrustManager platform = extended(store);
            X509ExtendedTrustManager publicRoots = extended(null);
            SSLContext built = SSLContext.getInstance("TLS");
            built.init(null, new TrustManager[] {new Either(publicRoots, platform)}, null);
            return built;
        } catch (GeneralSecurityException | java.io.IOException e) {
            throw new IllegalStateException("cannot build the platform trust: " + e.getMessage(), e);
        }
    }

    private static X509ExtendedTrustManager extended(KeyStore store) throws GeneralSecurityException {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509ExtendedTrustManager extended) {
                return extended;
            }
        }
        throw new IllegalStateException("the JVM has no X509 trust manager");
    }

    /** Public roots first; the platform CA when they refuse. Both check the host name. */
    private static final class Either extends X509ExtendedTrustManager {

        private final X509ExtendedTrustManager first;
        private final X509ExtendedTrustManager second;

        Either(X509ExtendedTrustManager first, X509ExtendedTrustManager second) {
            this.first = first;
            this.second = second;
        }

        private interface Check {
            void run(X509ExtendedTrustManager manager) throws CertificateException;
        }

        private void either(Check check) throws CertificateException {
            try {
                check.run(first);
            } catch (CertificateException publicRefused) {
                try {
                    check.run(second);
                } catch (CertificateException platformRefused) {
                    publicRefused.addSuppressed(platformRefused);
                    throw publicRefused;
                }
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            either(m -> m.checkServerTrusted(chain, authType, socket));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            either(m -> m.checkServerTrusted(chain, authType, engine));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            either(m -> m.checkServerTrusted(chain, authType));
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            either(m -> m.checkClientTrusted(chain, authType, socket));
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            either(m -> m.checkClientTrusted(chain, authType, engine));
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            either(m -> m.checkClientTrusted(chain, authType));
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return Stream.concat(Stream.of(first.getAcceptedIssuers()),
                    Stream.of(second.getAcceptedIssuers())).toArray(X509Certificate[]::new);
        }
    }
}
