package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>What the bootstrap writes into the deployer's settings store, and what it must never write
 * anywhere else</b> (qits-765). It replaced the guard over the generated extras file, which is gone
 * with qits-configuration: the deployer takes every deployment's environment from its
 * {@code pd_setting} rows, and {@link DeploymentSettings} is the bootstrap's whole contribution to
 * them.
 * <p>
 * The list is asserted EXACTLY. A key the run stops writing is a deployed service that loses a
 * per-installation value at its next deployment — the edge its certificate, postgres its password —
 * and a key that creeps in is a value the image should ship as a default instead.
 */
class DeploymentSettingsGuardTest {

    private static DeploymentSettings.Inputs inputs(int port, List<String> extraSans,
            String hetznerToken) {
        return new DeploymentSettings.Inputs("prod", "qits-dev.eu", port, true, "production",
                "hostmaster@qits-dev.eu", hetznerToken, "203.0.113.7", extraSans, "pg-superuser-secret",
                "push-token-secret", "abc123");
    }

    private static List<String> keys(List<DeploymentSettings.Setting> settings) {
        return settings.stream().map(s -> s.application() + " " + s.key()).toList();
    }

    @Test
    void theSettingsCoverEveryPerInstallationKeyAndNothingElse() {
        List<DeploymentSettings.Setting> settings =
                DeploymentSettings.of(inputs(8080, List.of(), "hetzner-secret"));

        // inputs() carries mode "production", the image's own default, so neither
        // QITS_EDGE_ACME_ENABLED nor QITS_EDGE_ACME_MODE is stated — and the TLS PEM rows are the
        // edge image's own now (qits-2009) and are never written here at all.
        assertThat(keys(settings)).containsExactly(
                "qits-deployments QITS_DOMAIN",
                "qits-deployments QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD",
                "qits-deployments QITS_PLATFORM_DEPLOYMENTS_REGISTRY_AUTH",
                "qits-edge QITS_EDGE_ACME_EMAIL",
                // The Hetzner token is qits-egress's route secret since qits-2618; the edge calls
                // through it and holds none.
                "qits-egress QITS_EGRESS_SECRET_HETZNER_DNS",
                "qits-edge QITS_EDGE_DNS_NODE_ADDRESS",
                // qits-dns's own copy of the node address (qits-3256).
                "qits-dns QITS_EDGE_DNS_NODE_ADDRESS",
                // Both edge variants inherit one forward key each, the private edge the record
                // switch, and the deployer refuses a variant whose key has no row; qits-dns writes
                // the zone (qits-3256, D6).
                "qits-edge QITS_EDGE_PRIVATE_DNS_FORWARD_TO",
                "qits-edge QITS_EDGE_OVERLAY_DNS_FORWARD_TO",
                "qits-edge QITS_EDGE_DNS_RECORDS_ENABLED",
                "qits-dns QITS_DNS_ZONE_MODE",
                "qits-ci QITS_CI_DAEMON_VERSION_OVERRIDE",
                "qits-githost-goservice QITS_REPOSITORIES_GIT_PUSH_TOKEN",
                "qits-projects QITS_REPOSITORIES_GIT_PUSH_TOKEN",
                "qits-oci-postgresql POSTGRES_PASSWORD");
    }

    @Test
    void theValuesAreThisRunsAndOneSecretIsOneValue() {
        List<DeploymentSettings.Setting> settings =
                DeploymentSettings.of(inputs(8080, List.of(), "hetzner-secret"));

        assertThat(value(settings, "qits-deployments", "QITS_DOMAIN")).isEqualTo("qits-dev.eu");
        assertThat(value(settings, "qits-deployments", "QITS_PLATFORM_DEPLOYMENTS_REGISTRY_AUTH"))
                .isEqualTo("true");
        assertThat(value(settings, "qits-edge", "QITS_EDGE_ACME_EMAIL"))
                .isEqualTo("hostmaster@qits-dev.eu");
        assertThat(value(settings, "qits-ci", "QITS_CI_DAEMON_VERSION_OVERRIDE"))
                .isEqualTo("abc123");
        // The admin password the deployer provisions with IS the superuser's postgres password.
        assertThat(value(settings, "qits-deployments",
                "QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD"))
                .isEqualTo(value(settings, "qits-oci-postgresql", "POSTGRES_PASSWORD"))
                .isEqualTo("pg-superuser-secret");
        // One push token, checked by the git host and presented by qits-projects.
        assertThat(value(settings, "qits-githost-goservice", "QITS_REPOSITORIES_GIT_PUSH_TOKEN"))
                .isEqualTo(value(settings, "qits-projects", "QITS_REPOSITORIES_GIT_PUSH_TOKEN"))
                .isEqualTo("push-token-secret");
        assertThat(value(settings, "qits-egress", "QITS_EGRESS_SECRET_HETZNER_DNS"))
                .isEqualTo("hetzner-secret");
    }

    @Test
    void everyCredentialIsMaskedByTheDeployerAndNeverPrinted() {
        List<DeploymentSettings.Setting> settings =
                DeploymentSettings.of(inputs(8080, List.of(), "hetzner-secret"));

        assertThat(settings).filteredOn(DeploymentSettings.Setting::secret)
                .extracting(s -> s.application() + " " + s.key())
                .containsExactlyInAnyOrder(
                        "qits-deployments QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD",
                        "qits-egress QITS_EGRESS_SECRET_HETZNER_DNS",
                        "qits-githost-goservice QITS_REPOSITORIES_GIT_PUSH_TOKEN",
                        "qits-projects QITS_REPOSITORIES_GIT_PUSH_TOKEN",
                        "qits-oci-postgresql POSTGRES_PASSWORD");
        for (DeploymentSettings.Setting setting : settings) {
            assertThat(setting.toString()).doesNotContain(setting.value());
        }
    }

    /**
     * <b>Only what applies.</b> The port is stated only when it differs from the images' default;
     * the DNS token and the node address beside it only when there is a token; the extra certificate names only when there are any.
     * {@code QITS_ARTIFACTS_REGISTRY_HOST} is retired and is never written at all, whatever the
     * port: the deployer derives its registry host from {@code QITS_DOMAIN} now.
     */
    @Test
    void aSettingARunHasNothingToSayAboutIsLeftUnwritten() {
        List<String> plain = keys(DeploymentSettings.of(inputs(8080, List.of(), "")));
        assertThat(plain).doesNotContain("qits-deployments QITS_PORT",
                "qits-deployments QITS_ARTIFACTS_REGISTRY_HOST", "qits-ci QITS_ARTIFACTS_REGISTRY_HOST",
                "qits-egress QITS_EGRESS_SECRET_HETZNER_DNS", "qits-edge QITS_EDGE_DNS_NODE_ADDRESS",
                "qits-edge QITS_EDGE_ACME_ADDITIONAL_NAMES");

        List<DeploymentSettings.Setting> moved = DeploymentSettings.of(
                inputs(9090, List.of("status.support.qits-dev.eu"), "hetzner-secret"));
        assertThat(value(moved, "qits-deployments", "QITS_PORT")).isEqualTo("9090");
        assertThat(keys(moved)).doesNotContain("qits-deployments QITS_ARTIFACTS_REGISTRY_HOST",
                "qits-ci QITS_ARTIFACTS_REGISTRY_HOST");
        assertThat(value(moved, "qits-edge", "QITS_EDGE_ACME_ADDITIONAL_NAMES"))
                .isEqualTo("status.support.qits-dev.eu");
        // qits-certificates wants the same names as the edge (qits-3273), and none when there are
        // none; qits-dns gets the node address only with the token, as the edge does.
        assertThat(value(moved, "qits-certificates", "QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES"))
                .isEqualTo("status.support.qits-dev.eu");
        assertThat(plain).doesNotContain("qits-certificates QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES",
                "qits-dns QITS_EDGE_DNS_NODE_ADDRESS");
        assertThat(value(moved, "qits-dns", "QITS_EDGE_DNS_NODE_ADDRESS")).isEqualTo("203.0.113.7");
    }

    /**
     * <b>qits-dns answers for both edges and writes the zone; no deployed edge writes</b>
     * (qits-3256, D6) — the live platform's rows, on every boot, ACME or not, token or not. Each
     * edge variant inherits its own forward key and the private edge the record switch, and the
     * deployer refuses a variant whose key has no row. The targets are qits-dns's wire alias in
     * this run's environment: the private edge forwards to the tunnel view, the overlay edge to the
     * overlay view. No flip is needed, because qits-dns is seed-deployed before the edges.
     */
    @Test
    void theEdgesForwardToQitsDnsWhichWritesTheZone() {
        for (DeploymentSettings.Inputs in : List.of(inputs(8080, List.of(), "hetzner-secret"),
                inputs(8080, List.of(), ""),
                new DeploymentSettings.Inputs("prod", "qits-dev.eu", 8080, false, "off",
                        "hostmaster@qits-dev.eu", "", "203.0.113.7", List.of(), "pg", "push", ""))) {
            List<DeploymentSettings.Setting> settings = DeploymentSettings.of(in);
            assertThat(value(settings, "qits-edge", "QITS_EDGE_PRIVATE_DNS_FORWARD_TO"))
                    .isEqualTo("prod-qits-dns:5300");
            assertThat(value(settings, "qits-edge", "QITS_EDGE_OVERLAY_DNS_FORWARD_TO"))
                    .isEqualTo("prod-qits-dns:53");
            assertThat(value(settings, "qits-edge", "QITS_EDGE_DNS_RECORDS_ENABLED"))
                    .isEqualTo("false");
            assertThat(value(settings, "qits-dns", "QITS_DNS_ZONE_MODE")).isEqualTo("write");
            assertThat(settings).filteredOn(s -> s.key().endsWith("_DNS_FORWARD_TO")
                            || s.key().equals("QITS_EDGE_DNS_RECORDS_ENABLED")
                            || s.key().equals("QITS_DNS_ZONE_MODE"))
                    .hasSize(4)
                    .allSatisfy(s -> assertThat(s.secret()).isFalse());
        }
    }

    @Test
    void anEdgeWithoutAcmeIsToldSoAndNothingAboutAnAccount() {
        List<DeploymentSettings.Setting> settings = DeploymentSettings.of(
                new DeploymentSettings.Inputs("prod", "qits-dev.eu", 8080, false, "off",
                        "hostmaster@qits-dev.eu", "token", "203.0.113.7", List.of(), "pg", "push",
                        ""));

        assertThat(keys(settings)).contains("qits-edge QITS_EDGE_ACME_ENABLED")
                .doesNotContain("qits-edge QITS_EDGE_ACME_MODE", "qits-edge QITS_EDGE_ACME_EMAIL",
                        "qits-egress QITS_EGRESS_SECRET_HETZNER_DNS",
                        "qits-ci QITS_CI_DAEMON_VERSION_OVERRIDE");
        // The image's own default is ACME on, so this installation states it only to turn it off.
        assertThat(value(settings, "qits-edge", "QITS_EDGE_ACME_ENABLED")).isEqualTo("false");
    }

    /**
     * <b>The image's own defaults are ACME on and mode production</b> (qits-2009): an installation
     * that matches both states neither row, and the TLS PEM rows never again at all.
     */
    @Test
    void acmeOnAtProductionWritesNeitherEnabledNorModeNorTls() {
        List<String> keys = keys(DeploymentSettings.of(new DeploymentSettings.Inputs("prod",
                "qits-dev.eu", 8080, true, "production", "hostmaster@qits-dev.eu", "token",
                "203.0.113.7", List.of(), "pg", "push", "")));

        assertThat(keys).doesNotContain("qits-edge QITS_EDGE_ACME_ENABLED",
                "qits-edge QITS_EDGE_ACME_MODE", "qits-edge QUARKUS_TLS_KEY_STORE_PEM_ACME_CERT",
                "qits-edge QUARKUS_TLS_KEY_STORE_PEM_ACME_KEY",
                "qits-edge QUARKUS_TLS_RELOAD_PERIOD");
        // The comparison is case-insensitive: a mode spelled any other way than lowercase still
        // matches the image's default and states nothing.
        List<String> keysMixedCase = keys(DeploymentSettings.of(new DeploymentSettings.Inputs(
                "prod", "qits-dev.eu", 8080, true, "Production", "hostmaster@qits-dev.eu", "token",
                "203.0.113.7", List.of(), "pg", "push", "")));
        assertThat(keysMixedCase).doesNotContain("qits-edge QITS_EDGE_ACME_MODE");
    }

    /** ACME on but staging, the one case this installation differs from the image: MODE is stated. */
    @Test
    void acmeOnAtStagingWritesModeButNotEnabled() {
        List<DeploymentSettings.Setting> settings = DeploymentSettings.of(
                new DeploymentSettings.Inputs("prod", "qits-dev.eu", 8080, true, "staging",
                        "hostmaster@qits-dev.eu", "token", "203.0.113.7", List.of(), "pg", "push",
                        ""));

        assertThat(keys(settings)).doesNotContain("qits-edge QITS_EDGE_ACME_ENABLED")
                .contains("qits-edge QITS_EDGE_ACME_MODE");
        assertThat(value(settings, "qits-edge", "QITS_EDGE_ACME_MODE")).isEqualTo("staging");
    }

    /** ACME off, the one case this installation differs from the image: ENABLED is stated false. */
    @Test
    void acmeOffWritesEnabledFalse() {
        List<DeploymentSettings.Setting> settings = DeploymentSettings.of(
                new DeploymentSettings.Inputs("prod", "qits-dev.eu", 8080, false, "off",
                        "hostmaster@qits-dev.eu", "token", "203.0.113.7", List.of(), "pg", "push",
                        ""));

        assertThat(keys(settings)).containsOnlyOnce("qits-edge QITS_EDGE_ACME_ENABLED");
        assertThat(value(settings, "qits-edge", "QITS_EDGE_ACME_ENABLED")).isEqualTo("false");
    }

    /** A blank password is a bug in the run, never a row: it would deploy a database nobody opens. */
    @Test
    void aMissingRequiredValueStopsRatherThanWritingAnEmptyRow() {
        assertThatThrownBy(() -> DeploymentSettings.of(new DeploymentSettings.Inputs("prod",
                "qits-dev.eu", 8080, true, "production", "a@b", "", "203.0.113.7", List.of(), null, "push", "")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD")
                .hasMessageNotContaining("push");
    }

    /**
     * <b>An application's credential is a resource the deployer injects, never a setting.</b> A
     * row would be written after the injected triple, win, and outlive every rotation of it.
     */
    @Test
    void noSettingCarriesAnIdentity() {
        assertThat(keys(DeploymentSettings.of(inputs(9090, List.of("x.qits-dev.eu"), "t"))))
                .noneMatch(key -> key.contains(" QITS_RESOURCE_") || key.contains(" QITS_IDP_CLIENT")
                        || key.contains(" QITS_OIDC_CLIENT_") || key.contains(" QUARKUS_OIDC_CLIENT_"));
    }

    /**
     * <b>Nothing writes qits-configuration, and nothing points the deployer at it.</b> The service
     * is retired (qits-1396): its import door, the flip variable and its wire alias would each be a
     * boot that waits on, or writes into, a service that is no longer deployed.
     */
    @Test
    void nothingInTheProgramWritesOrDialsQitsConfiguration() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (line.startsWith("*") || line.startsWith("//") || line.startsWith("/*")) {
                        continue;
                    }
                    if (line.contains("/configuration/api") || line.contains("/configuration/q")
                            || line.contains("QITS_PLATFORM_DEPLOYMENTS_EXTRAS_URL")
                            || line.contains("\"configuration\"")
                            || line.contains("qits-configuration")) {
                        offenders.add(file + ":" + (i + 1) + ": " + line);
                    }
                }
            }
        }
        assertThat(offenders).isEmpty();
        assertThat(PlatformModel.CORE).doesNotContain("configuration");
        // Retired with its submodules: the derivation has neither, because the wrapper has neither.
        assertThat(EstateFixture.estate().repos()).doesNotContain("configuration",
                "spa-configuration");
    }

    private static String value(List<DeploymentSettings.Setting> settings, String application,
            String key) {
        return settings.stream()
                .filter(s -> s.application().equals(application) && s.key().equals(key))
                .map(DeploymentSettings.Setting::value)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + application + " " + key));
    }
}
