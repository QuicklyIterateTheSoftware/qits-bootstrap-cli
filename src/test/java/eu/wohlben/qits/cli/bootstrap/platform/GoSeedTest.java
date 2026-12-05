package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The platform's Go modules a Go seed image resolves (qits-3155). */
class GoSeedTest {

    /**
     * Every platform module the go.mod requires, direct or indirect, found by its shape and never
     * by this run's domain; third-party modules are none of the seed's business.
     */
    @Test
    void thePlatformModulesAreFoundByTheirShape() {
        var modules = GoSeed.modules("""
                module qits.example.org/qits-githost-goservice

                go 1.27.0

                require qits.example.org/qits-eventstream-golib v0.20261204.201138

                require (
                \tgithub.com/jackc/pgx/v5 v5.13.0
                \tqits.example.org/qits-integrations-golib/contracts v0.20260905.81632 // indirect
                \tqits.example.org/qits-eventstream-golib v0.20261204.201138
                )
                """);

        assertThat(modules).containsExactly(
                new GoSeed.Module("qits.example.org/qits-eventstream-golib", "v0.20261204.201138",
                        "qits-eventstream-golib", ""),
                new GoSeed.Module("qits.example.org/qits-integrations-golib/contracts",
                        "v0.20260905.81632", "qits-integrations-golib", "/contracts"));
        assertThat(modules.get(1).release()).isEqualTo("2026.905.81632");
        assertThat(modules.get(1).tree()).isEqualTo("go/qits-integrations-golib@2026.905.81632");
        assertThat(modules.get(1).seen("/qits-m2"))
                .isEqualTo("/qits-m2/go/qits-integrations-golib@2026.905.81632/contracts");
    }

    /** The owner ruling's mapping, backwards: month and day padded, the time not. */
    @Test
    void aGoVersionNamesItsCalverRelease() {
        assertThat(GoSeed.calver("v0.20261204.81632")).isEqualTo("2026.1204.81632");
        assertThat(GoSeed.calver("v0.20260905.1")).isEqualTo("2026.905.1");
        assertThatThrownBy(() -> GoSeed.calver("v1.2.3"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("v0.YYYYMMDD");
    }
}
