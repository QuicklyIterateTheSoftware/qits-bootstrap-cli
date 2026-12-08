package eu.wohlben.qits.cli.bootstrap.platform;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>What this installation tells the deployer that no image can ship</b> (qits-765): the
 * per-application environment variables the bootstrap writes into qits-deployments' settings
 * store, {@code PUT /deployments/api/settings/{application}/{environment}/{key}}.
 * <p>
 * <b>The deployer reads nothing else.</b> Every deployment takes its environment from the
 * {@code pd_setting} rows of its (application, environment), and its shape — volumes, binds,
 * publishes, aliases — from the repository's own {@code .config/qits/deployments.yml}. What used to
 * be the generated extras file, imported into qits-configuration, is gone with both: the values that
 * are the same on every platform became each image's code defaults, and what is left here is what
 * only this run knows — a domain, a password it generated, the port it was told, the ACME account.
 * <p>
 * <b>Only what applies is stated.</b> {@code QITS_PORT} names only when the port is not the
 * images' default of 8080, the daemon override only when this run built one, the DNS token
 * (qits-egress's route secret) and the edge's node address beside it only when there is a token,
 * the additional certificate names only when there are any. A key a run has
 * nothing to say about is left unwritten rather than written empty.
 * <p>
 * <b>Values are never printed.</b> {@link Setting#toString} names the place and the key alone,
 * because a setting is the one object here that holds a password in clear.
 */
public final class DeploymentSettings {

    /** qits-dns's tunnel view, which the private edge forwards to (qits-3256). */
    public static final int DNS_TUNNEL_PORT = 5300;

    /** qits-dns's overlay view, which the overlay edge forwards to (qits-3256). */
    public static final int DNS_OVERLAY_PORT = 53;

    /** The deployer's own default for {@code QITS_PORT}, which a setting need not repeat. */
    public static final int DEFAULT_PORT = 8080;

    /**
     * <b>The row that makes qits-certificates the writer</b> (qits-3273), written by the
     * {@code certificates-writer} phase after the seed deploys and never by {@link #of}.
     * <p>
     * A writer imports nothing from the edges' volume; only a follower does. A cold boot's first
     * certificate is the seed edge's, on that volume. So qits-certificates is seed-deployed as a
     * follower, imports it (and the ACME account key) at its first start and serves it; the row
     * then turns it into the writer at its train deploy, which keeps serving what it imported and
     * orders nothing until renewal. Written up front, it would order at once through a
     * qits-egress the train has not deployed yet, and hand every {@code tls: wildcard} service its
     * temporary platform-CA certificate in the meantime.
     */
    public static final Setting CERTIFICATES_WRITER = new Setting(
            PlatformModel.application("certificates"), "QITS_CERTIFICATES_ACME_WRITER", "true", false);

    private DeploymentSettings() {
    }

    /**
     * One row of the settings store.
     *
     * @param application the APPLICATION name ({@code qits-edge}), never the repository's
     * @param key         an environment variable name
     * @param value       the value, in clear — never logged
     * @param secret      whether the deployer masks it on every read
     */
    public record Setting(String application, String key, String value, boolean secret) {
        @Override
        public String toString() {
            return application + " " + key + (secret ? " (secret)" : "");
        }
    }

    /** What this run knows that the settings are made of. */
    public record Inputs(String envName, String domain, int port, boolean acmeEnabled,
            String acmeMode, String acmeEmail, String hetznerToken, String nodeAddress,
            List<String> extraSans, String postgresPassword, String pushToken, String daemonSha) {
    }

    /**
     * Every setting this installation states, in the order they are written: the deployer first,
     * because its self-update is what reads its own rows, then each application in the order the
     * seed deploys meet them.
     */
    public static List<Setting> of(Inputs in) {
        List<Setting> settings = new ArrayList<>();
        String deployments = PlatformModel.application("deployments");
        // NOTHING PROPAGATES TO THE PROPAGATOR. The deployer writes QITS_DOMAIN into every container
        // it deploys, so this is the one application whose own rows must carry it: its successor
        // is started from them.
        settings.add(plain(deployments, "QITS_DOMAIN", in.domain()));
        // The credential it provisions every other application's database with. The seed stack
        // spells the same value, and qits-oci-postgresql's row below is the other half of it.
        settings.add(secret(deployments, "QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD",
                in.postgresPassword()));
        // Every pull carries a bearer since the registry flip; false is a deployer that can pull
        // nothing.
        settings.add(plain(deployments, "QITS_PLATFORM_DEPLOYMENTS_REGISTRY_AUTH", "true"));
        // The host side of the edge's `${QITS_PORT}:8080` publish, resolved by the deployer from
        // its own QITS_PORT. Stated only when it is not the default the deployer already has.
        // NO registry-host row beside it any more: the deployer DERIVES the registry host from
        // QITS_DOMAIN above (registry.qits.<domain>) rather than reading one stated here.
        if (in.port() != DEFAULT_PORT) {
            settings.add(plain(deployments, "QITS_PORT", String.valueOf(in.port())));
        }

        String edge = PlatformModel.application("edge");
        String certificates = PlatformModel.application("certificates");
        // qits-certificates ORDERS THE PUBLIC CERTIFICATE, AND NO DEPLOYED EDGE DOES (qits-3257,
        // qits-3273): the live platform's end state since cutover C2. So the deployed edge is told
        // ACME is off, always — and the row has to exist anyway: qits-edge-private inherits
        // QITS_EDGE_ACME_ENABLED and QITS_EDGE_ACME_EMAIL, and the deployer refuses a variant whose
        // inherited key has no row. `false` also differs from the image default `true`, which the
        // deployer would retire as redundant and then refuse the variant over (qits-3437).
        // The SEED edge is not affected: the stack file configures it, and it still orders the
        // boot's first certificate itself (DomainTokens).
        settings.add(plain(edge, "QITS_EDGE_ACME_ENABLED", "false"));
        settings.add(plain(edge, "QITS_EDGE_ACME_EMAIL", in.acmeEmail()));
        // The mode qits-certificates orders from, always: its own default is staging. Whether it
        // orders at all, QITS_CERTIFICATES_ACME_WRITER, is NOT written here — see
        // CERTIFICATES_WRITER: it has to start once as a follower first, to take over the seed
        // edge's certificate.
        settings.add(plain(certificates, "QITS_CERTIFICATES_ACME_MODE",
                in.acmeEnabled() ? in.acmeMode() : "off"));
        if (in.acmeEnabled()) {
            // THE TOKEN IS qits-egress'S (qits-2523, qits-2618). qits-certificates (DNS-01 TXT
            // records) and qits-dns (the zone) send their Hetzner calls to qits-egress's `hetzner`
            // route with their own qits bearer, and qits-egress injects the token held in its
            // route secret QITS_EGRESS_SECRET_<NAME>. A VALUE, because the deployer mounts no swarm
            // secrets. (The SEED edge alone calls Hetzner directly, from the swarm secret the stack
            // file mounts — see DomainTokens.)
            if (present(in.hetznerToken())) {
                settings.add(secret(PlatformModel.application("egress"),
                        "QITS_EGRESS_SECRET_HETZNER_DNS", in.hetznerToken()));
                // The live platform keeps this row; no current edge reads it (qits-3256 D3).
                settings.add(plain(edge, "QITS_EDGE_DNS_NODE_ADDRESS", in.nodeAddress()));
                // THE SAME ADDRESS FOR qits-dns (qits-3256), under the same key: a setting of
                // qits-dns itself, since a main application cannot inherit one. It is what qits-dns
                // writes node.<domain> with, as the zone's writer.
                settings.add(plain(PlatformModel.application("dns"), "QITS_EDGE_DNS_NODE_ADDRESS",
                        in.nodeAddress()));
            }
            // Names the derived wildcards cannot reach; usually none, and then no key.
            if (in.extraSans() != null && !in.extraSans().isEmpty()) {
                settings.add(plain(edge, "QITS_EDGE_ACME_ADDITIONAL_NAMES",
                        String.join(",", in.extraSans())));
                // AND THE SAME NAMES FOR qits-certificates (qits-3257, qits-3273), so the names it
                // wants are the edge's. In follower mode they shape its staging proof; after its
                // writer cutover, what it orders.
                settings.add(plain(certificates,
                        "QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES", String.join(",", in.extraSans())));
            }
        }
        // qits-dns ANSWERS AND WRITES THE ZONE, AND THE EDGES DO NEITHER (qits-3256, D6), from
        // the first deployment on: the live platform's end state, with no flip. This holds because
        // qits-dns is seed-deployed after qits-events and before the edges (SEED_DEPLOYED), so
        // every forward target answers before an edge forwards to it. Each edge variant inherits
        // its own forward key, and the private edge the record switch; the deployer refuses a
        // variant whose inherited key has no row, so all are written on every boot.
        //
        // Who writes the zone when: before qits-dns is up, the bootstrap creates node.<domain> and
        // registry.qits.<domain> itself (dns-records, qits-3273). No edge writes. qits-dns writes
        // through qits-egress once the train deploys it, and until then the zone keeps those two.
        String dns = PlatformModel.application("dns");
        String dnsAlias = PlatformModel.wireAlias("dns", in.envName());
        settings.add(plain(edge, "QITS_EDGE_PRIVATE_DNS_FORWARD_TO", dnsAlias + ":" + DNS_TUNNEL_PORT));
        settings.add(plain(edge, "QITS_EDGE_OVERLAY_DNS_FORWARD_TO", dnsAlias + ":" + DNS_OVERLAY_PORT));
        settings.add(plain(edge, "QITS_EDGE_DNS_RECORDS_ENABLED", "false"));
        settings.add(plain(dns, "QITS_DNS_ZONE_MODE", "write"));

        String ci = PlatformModel.application("ci");
        // THE DAEMON EVERY STEP CONTAINER DOWNLOADS, as the override: a freshly bootstrapped
        // platform has released no daemon, and its only binary is the digest this run uploaded and
        // named nothing else — while qits-ci's ordinary answer is the version its protocol jar
        // pins, which no store here holds. Deleting this row once a released daemon's version is
        // pinned hands the decision back to the pin.
        if (present(in.daemonSha())) {
            settings.add(plain(ci, "QITS_CI_DAEMON_VERSION_OVERRIDE", in.daemonSha()));
        }
        // ONE PUSH TOKEN, TWO HOLDERS: the git host checks it and qits-projects presents it.
        settings.add(secret(PlatformModel.application(PlatformModel.GITHOST),
                "QITS_REPOSITORIES_GIT_PUSH_TOKEN", in.pushToken()));
        settings.add(secret(PlatformModel.application("projects"),
                "QITS_REPOSITORIES_GIT_PUSH_TOKEN", in.pushToken()));

        // The superuser the deployer's admin password above logs in as. No phase of this boot
        // deploys postgres — it stays the seed service — so this row is for a deployer that ever
        // redeploys it, which must then not initdb with the image's default password.
        settings.add(secret(PlatformModel.application("oci-postgresql"), "POSTGRES_PASSWORD",
                in.postgresPassword()));
        return List.copyOf(settings);
    }

    private static Setting plain(String application, String key, String value) {
        return new Setting(application, key, required(application, key, value), false);
    }

    private static Setting secret(String application, String key, String value) {
        return new Setting(application, key, required(application, key, value), true);
    }

    /**
     * A blank where a value is owed is a bug in the run, not something to write: an empty
     * password row would deploy a database nobody can log in to.
     */
    private static String required(String application, String key, String value) {
        if (!present(value)) {
            throw new IllegalStateException("no value for " + application + " " + key
                    + " — the phase that resolves it has not run");
        }
        return value;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
