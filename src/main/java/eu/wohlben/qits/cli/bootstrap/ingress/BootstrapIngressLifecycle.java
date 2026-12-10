package eu.wohlben.qits.cli.bootstrap.ingress;

import eu.wohlben.qits.cli.bootstrap.config.BootstrapConfig;
import eu.wohlben.qits.cli.bootstrap.phases.Boot;
import eu.wohlben.qits.cli.bootstrap.platform.Docker;
import eu.wohlben.qits.cli.bootstrap.platform.DomainTokens;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Owns the disposable ingress for exactly one bootstrap run: the progress page on port 80 until
 * the boot ends. Port 443 it gives up before the seed stack starts, to the seed registry
 * ({@link #releaseTls}). No edge takes the door over any more (qits-3273). It holds no credential — it serves no route
 * that needs one.
 */
public final class BootstrapIngressLifecycle {

    public static final String CONTAINER = "qits-bootstrap-edge";
    private static final String LABEL = "qits.bootstrap.ingress";
    private static final String STATE_FILE = ".qits-bootstrap-edge.env";
    /**
     * What public mode serves, and what decides whether it can (qits-3261): the volume the seed
     * qits-certificates exports its served certificate to for the seed registry
     * ({@code DomainTokens.SEED_TLS_VOLUME}). A rerun finds the pair the last seed exported; a cold
     * host finds it empty and gets the port-80 mode. Never {@code qits-certificates-ca}: that
     * volume holds the CA key.
     */
    static final String CERTIFICATE_VOLUME = DomainTokens.SEED_TLS_VOLUME;
    /**
     * The two files the ingress is configured with, in the export's layout ({@code SeedExport} in
     * qits-certificates-service): {@code current} links the newest version. Their presence IS the
     * mode decision.
     */
    static final String CERTIFICATE = "/cert/current/tls.crt";
    static final String CERTIFICATE_KEY = "/cert/current/tls.key";
    /** The mode as the state file spells it, so a retry serves what the first attempt started. */
    static final String MODE_KEY = "QITS_BOOTSTRAP_INGRESS_MODE";
    private final Boot boot;
    /**
     * <b>Where this run's ingress listens, decided once and read by everything that has to agree
     * with it</b>: the publish, the TLS environment and the address the operator is given. It lives
     * here rather than in the run state
     * because this class is the only thing that decides it — and because a run with no ingress at
     * all still has to answer the question, which it does with LOOPBACK.
     */
    private BootstrapIngressMode mode;

    public BootstrapIngressLifecycle(Boot boot) {
        this.boot = boot;
    }

    /** Before compose: decides the mode and the expiry a retry has to serve again. */
    public void prepare(Consumer<String> out) throws IOException {
        BootstrapConfig config = boot.config;
        if (!config.bootstrapIngress()) {
            return;
        }
        if (!config.web()) {
            throw new IllegalStateException("QITS_BOOTSTRAP_INGRESS requires QITS_WEB=1: its fixed UI "
                    + "upstream is qits-bootstrap-cli:" + config.webPort());
        }
        Path file = stateFile();
        if (Files.isRegularFile(file) && restore(file, out)) {
            boot.state.bootstrapIngressEnvFile = file;
            return;
        }
        mode = decide(out);
        long expiresAt = Instant.now().plus(config.bootstrapIngressTtl()).getEpochSecond();
        boot.state.bootstrapIngressExpiresAt = expiresAt;
        Files.writeString(file, "", StandardCharsets.UTF_8);
        secure(file);
        boot.state.bootstrapIngressEnvFile = file;
        out.accept("  bootstrap edge prepared (" + mode() + ", expires "
                + Instant.ofEpochSecond(expiresAt) + ")");
    }

    /** Before the seed stack: start independently of the normal edge and its deployment configuration. */
    public void start(Consumer<String> out) throws IOException {
        if (!boot.config.bootstrapIngress()) {
            return;
        }
        reconcile(out);
        if (boot.docker.allNames().contains(CONTAINER)) {
            out.accept("  bootstrap edge retained across worker retry");
            return;
        }
        if (mode() == BootstrapIngressMode.PUBLIC_TLS && seedEdgeUp()) {
            // A rerun over a seed stack this boot already started: the seed registry holds 443 (it
            // serves registry.qits.<domain> to the pushes), so the progress page takes 80 alone.
            mode = BootstrapIngressMode.PUBLIC_HTTP;
            out.accept("  the seed registry already holds 443 — the bootstrap ingress serves the "
                    + "progress page on port 80 only");
        }
        String image = boot.docker.selfImage();
        if (image == null) {
            throw new IllegalStateException("cannot identify this bootstrap payload image for bootstrap ingress");
        }
        writeEnvironment();
        // The supervisor starts before qits-net exists, so the edge attaches it after the worker's
        // network phase. Its browser port is never published independently.
        if (boot.docker.allNames().contains("qits-bootstrap-progress")
                && !boot.docker.networksOf("qits-bootstrap-progress").contains(Boot.NETWORK)) {
            boot.docker.networkConnect(Boot.NETWORK, "qits-bootstrap-progress", out);
        }
        HostRunSpec.Builder edge = HostRunSpec.detached(CONTAINER, image)
                .label(LABEL, "true")
                .label(LABEL + ".expires-at", String.valueOf(boot.state.bootstrapIngressExpiresAt))
                .restart("unless-stopped")
                .network(Boot.NETWORK)
                .capDrop("ALL")
                .securityOpt("no-new-privileges");
        if (mode() == BootstrapIngressMode.PUBLIC_TLS) {
            // The only ingress mount is the retained certificate pair, read-only. This container
            // receives neither the Docker socket nor any platform/configuration volume.
            edge.publish("80:8080").publish("443:8443").volume(CERTIFICATE_VOLUME + ":/cert:ro");
        } else if (mode() == BootstrapIngressMode.PUBLIC_HTTP) {
            // The same public door with no TLS half: no 443 publish, no certificate mount, and no
            // TLS environment — the server then listens plainly on its one port and redirects
            // nothing.
            edge.publish("80:8080");
        } else {
            edge.publish(boot.config.bootstrapIngressBind() + ":"
                    + boot.config.bootstrapIngressPort() + ":8080");
        }
        edge.envFile(boot.state.bootstrapIngressEnvFile.toString()).args("bootstrap-edge");
        Cmd command = Cmd.of(Docker.argv(edge.build()));
        Boot.must(boot.docker.run(command, out), "starting the bootstrap ingress failed");
        out.accept("  bootstrap ingress: " + address() + " (" + description()
                + ", expires " + Instant.ofEpochSecond(boot.state.bootstrapIngressExpiresAt) + ")");
    }

    /**
     * <b>Gives 443 to the seed registry</b> — see {@code SeedPhases.registryTlsHandoff}: every
     * image push of the boot goes to {@code registry.qits.<domain>}, which arrives on this host's
     * 443, and the seed qits-artifacts answers it there itself (qits-3273). An ingress in {@code PUBLIC_TLS} mode is
     * restarted as {@code PUBLIC_HTTP}: the same progress page on port 80, no TLS half. The mode is
     * recorded in the state file as every start records it, so a worker retry restores the
     * port-80-only ingress rather than binding 443 again.
     *
     * @return whether there was a 443 to give up
     */
    public boolean releaseTls(Consumer<String> out) throws IOException {
        if (!holdsTls()) {
            return false;
        }
        out.accept("  the bootstrap ingress gives 443 to the seed registry; the progress page stays "
                + "on http://" + boot.config.requiredDomain());
        if (boot.docker.allNames().contains(CONTAINER)) {
            boot.docker.removeContainer(CONTAINER, out);
        }
        mode = BootstrapIngressMode.PUBLIC_HTTP;
        start(out);
        return true;
    }

    /** Whether this run's ingress holds 443 — the one case {@link #releaseTls} has work in. */
    public boolean holdsTls() {
        return boot.config.bootstrapIngress() && mode() == BootstrapIngressMode.PUBLIC_TLS;
    }

    /**
     * Where a person reaches the live progress page right now — {@code https://<domain>} in
     * {@code PUBLIC_TLS}, {@code http://<domain>} once {@link #releaseTls} has run, the loopback
     * door otherwise. What the handoff tells the operator, the open page and the closing report.
     */
    public String progressAddress() {
        return address();
    }

    /** Whether this boot's seed stack already runs the registry — the holder of 443 from then on. */
    private boolean seedEdgeUp() {
        return boot.docker.serviceNames().contains(Docker.stackService(Docker.STACK,
                PlatformModel.wireAlias(PlatformModel.ARTIFACTS, boot.config.envName())));
    }

    /** Safe to call for every outcome, including Ctrl-C and an earlier failed phase. */
    public void stop(Consumer<String> out) {
        try {
            if (boot.docker.allNames().contains(CONTAINER)) {
                boot.docker.removeContainer(CONTAINER, out);
            }
        } finally {
            if (boot.state.bootstrapIngressEnvFile != null) {
                try {
                    Files.deleteIfExists(boot.state.bootstrapIngressEnvFile);
                } catch (IOException ignored) {
                    // The container is already gone; an owner-readable file is safer than a broad delete.
                }
            }
        }
    }

    /** Takes only expired containers carrying our exact label; an active bootstrap is untouched. */
    private void reconcile(Consumer<String> out) {
        ProcessResult result = boot.docker.psAll(List.of("label=" + LABEL + "=true"),
                "{{.Names}}|{{.Label \"" + LABEL + ".expires-at\"}}");
        if (!result.ok()) {
            return;
        }
        long now = Instant.now().getEpochSecond();
        for (String line : result.captured()) {
            String[] parts = line.trim().split("\\|", 2);
            if (parts.length == 2 && expired(parts[1], now)) {
                out.accept("  removing expired bootstrap ingress " + parts[0]);
                boot.docker.removeContainer(parts[0], out);
            }
        }
        // Do not take an unlabelled same-name container. It is not evidence it belongs to this
        // bootstrap, and Docker's name collision is a safer, actionable failure than deleting it.
    }

    private void writeEnvironment() throws IOException {
        String text = String.join("\n",
                "QITS_WEB_BIND=false",
                "QITS_BOOTSTRAP_INGRESS_INTERNAL_PORT=8080",
                "QITS_BOOTSTRAP_INGRESS_HOST=" + ingressHost(),
                "QITS_BOOTSTRAP_INGRESS_EXPIRES_AT=" + boot.state.bootstrapIngressExpiresAt,
                "QITS_BOOTSTRAP_INGRESS_UI_UPSTREAM=http://qits-bootstrap-progress:" + boot.config.webPort(),
                // Recorded so a worker retry serves what the first attempt started: the retained
                // container is not restarted, and the address the operator is given has to be the
                // one it already listens on.
                MODE_KEY + "=" + mode());
        if (mode() == BootstrapIngressMode.PUBLIC_TLS) {
            text += "\nQITS_BOOTSTRAP_INGRESS_TLS_PORT=8443"
                    + "\nQITS_BOOTSTRAP_INGRESS_TLS_CERTIFICATE=" + CERTIFICATE
                    + "\nQITS_BOOTSTRAP_INGRESS_TLS_KEY=" + CERTIFICATE_KEY;
        }
        text += "\n";
        Files.writeString(boot.state.bootstrapIngressEnvFile, text, StandardCharsets.UTF_8);
        secure(boot.state.bootstrapIngressEnvFile);
    }

    /** Reuses what the retained edge was started with on a retry, while it has not expired. */
    private boolean restore(Path file, Consumer<String> out) throws IOException {
        java.util.Map<String, String> values = new java.util.HashMap<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            int equals = line.indexOf('=');
            if (equals > 0) values.put(line.substring(0, equals), line.substring(equals + 1));
        }
        String expiry = values.get("QITS_BOOTSTRAP_INGRESS_EXPIRES_AT");
        if (expiry == null) return false;
        long expiresAt;
        try { expiresAt = Long.parseLong(expiry); } catch (NumberFormatException bad) { return false; }
        if (expiresAt <= Instant.now().getEpochSecond()) return false;
        boot.state.bootstrapIngressExpiresAt = expiresAt;
        // A state file from a run older than the three modes records none; deciding afresh is the
        // right answer there, because the certificate volume says the same thing it said then.
        mode = BootstrapIngressMode.of(values.get(MODE_KEY), null);
        if (mode == null) {
            mode = decide(out);
        }
        out.accept("  bootstrap edge retained (expires " + Instant.ofEpochSecond(expiresAt) + ")");
        return true;
    }

    /**
     * <b>WHICH MODE THIS RUN IS IN, and it is decided by what is on the certificate volume.</b>
     * <p>
     * Configuration decides only whether public mode is wanted at all, and it is on by default.
     * What it cannot decide is whether the machine can serve TLS, because
     * that is a fact about the volume — a re-bootstrap keeps the pair its last run wrote, a fresh
     * host has an empty volume, and the placeholder certificate is written forty phases below this
     * one. Asking the volume is the only honest question, and asking it wrongly is a door that
     * does not answer.
     * <p>
     * The probe runs {@code test -f} on the two paths the ingress would be CONFIGURED with, in this
     * program's own payload image, mounting the volume read-only. Where the image cannot be
     * identified the answer is TLS, which is what this did before there were three modes — and
     * {@code start} refuses a run with no payload image two phases later anyway.
     */
    private BootstrapIngressMode decide(Consumer<String> out) {
        BootstrapIngressMode decided = decide(boot.config.bootstrapIngressPublic(),
                certificatePairPresent());
        if (decided == BootstrapIngressMode.PUBLIC_HTTP) {
            out.accept("  " + CERTIFICATE_VOLUME + " holds no certificate pair yet — the bootstrap "
                    + "ingress serves " + boot.config.requiredDomain() + " over plain HTTP "
                    + "on port 80 for this run");
        }
        return decided;
    }

    /** The decision itself, so the two facts it turns on can be read without a docker daemon. */
    static BootstrapIngressMode decide(boolean publicWanted, boolean certificatePresent) {
        if (!publicWanted) {
            return BootstrapIngressMode.LOOPBACK;
        }
        return certificatePresent
                ? BootstrapIngressMode.PUBLIC_TLS : BootstrapIngressMode.PUBLIC_HTTP;
    }

    private boolean certificatePairPresent() {
        String image = boot.docker.selfImage();
        if (image == null) {
            return true;
        }
        return boot.docker.run(Cmd.of(Docker.argv(HostRunSpec.removed(image)
                .volume(CERTIFICATE_VOLUME + ":/cert:ro")
                .entrypoint("sh")
                .args("-c", "test -f " + CERTIFICATE + " -a -f " + CERTIFICATE_KEY)
                .build())), null).ok();
    }

    /**
     * The mode this run decided. Before {@code prepare} has decided it — and for a run that never
     * prepares an ingress at all — it is what configuration alone implies, which is what every
     * consumer read before the certificate volume had a say.
     */
    public BootstrapIngressMode mode() {
        return mode != null ? mode
                : decide(boot.config.bootstrapIngress()
                        && boot.config.bootstrapIngressPublic(), true);
    }

    /** The seam the address tests drive: a decided mode without a docker daemon to ask. */
    void mode(BootstrapIngressMode decided) {
        this.mode = decided;
    }

    /** Where a person reaches the live progress page while this runs. */
    String address() {
        return mode().isPublic()
                ? mode().scheme() + "://" + ingressHost()
                : "http://" + boot.config.bootstrapIngressHost() + ":"
                        + boot.config.bootstrapIngressPort();
    }

    private String description() {
        return switch (mode()) {
            case PUBLIC_TLS -> "TLS domain handoff";
            case PUBLIC_HTTP -> "plain HTTP on the domain, no certificate on the volume yet";
            case LOOPBACK -> "loopback-published";
        };
    }

    private String ingressHost() {
        return mode().isPublic()
                ? boot.config.requiredDomain() : boot.config.bootstrapIngressHost();
    }

    /** Keep the state file on the same durable host mount as the supervisor journal. */
    private static Path stateFile() {
        return stateFile(System.getenv("QITS_PROGRESS_FILE"));
    }

    static Path stateFile(String progress) {
        if (progress != null && !progress.isBlank()) {
            Path journal = Path.of(progress).toAbsolutePath().normalize();
            Path parent = journal.getParent();
            if (parent != null) {
                return parent.resolve(STATE_FILE);
            }
        }
        return Path.of(STATE_FILE).toAbsolutePath().normalize();
    }

    private static boolean expired(String value, long now) {
        try {
            return Long.parseLong(value) <= now;
        } catch (NumberFormatException absentOrBad) {
            return true;
        }
    }

    private static void secure(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, Set.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // The payload's Linux filesystem supports POSIX permissions; this keeps tests portable.
        }
    }
}
