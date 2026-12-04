package eu.wohlben.qits.cli.bootstrap.phases;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The script runs on the host and cannot be run here, so what is tested is what it SAYS it writes
 * and how its verdict is read — the two halves a typo would otherwise take to a real machine.
 */
class HostBbrTest {

    private static final String SCRIPT = HostBbr.script();

    @Test
    void itWritesTheModuleAndTheSysctlFile() {
        assertThat(SCRIPT)
                .contains("write /etc/modules-load.d/qits-bbr.conf")
                .contains("\ntcp_bbr\n")
                .contains("write /etc/sysctl.d/90-qits-bbr.conf")
                .contains("\nnet.ipv4.tcp_congestion_control=bbr\n");
    }

    @Test
    void theModuleIsLoadedBeforeAnythingIsWrittenOrApplied() {
        int modprobe = SCRIPT.indexOf("modprobe tcp_bbr");
        assertThat(modprobe).isNotNegative();
        assertThat(modprobe).isLessThan(SCRIPT.indexOf("write /etc/modules-load.d/"));
        assertThat(modprobe).isLessThan(SCRIPT.indexOf("sysctl -w net.ipv4.tcp_congestion_control=bbr"));
        // A kernel with no bbr says so in the verdict and writes nothing.
        assertThat(SCRIPT.indexOf("state available=no")).isLessThan(SCRIPT.indexOf("write() {"));
    }

    @Test
    void itScansEverySysctlSourceAndSkipsItsOwnFile() {
        assertThat(HostBbr.SYSCTL_SOURCES).contains("/etc/sysctl.conf", "/etc/sysctl.d/*.conf",
                "/run/sysctl.d/*.conf", "/usr/local/lib/sysctl.d/*.conf",
                "/usr/lib/sysctl.d/*.conf", "/lib/sysctl.d/*.conf");
        assertThat(SCRIPT).contains(String.join(" ", HostBbr.SYSCTL_SOURCES))
                .contains("[ \"$real\" = /etc/sysctl.d/90-qits-bbr.conf ] && continue")
                // Both spellings sysctl accepts.
                .contains("net[./]ipv4[./]tcp_congestion_control")
                // Only a file applied after ours can put cubic back; one sorting before is overridden.
                .contains("\"$name\" 90-qits-bbr.conf | LC_ALL=C sort | tail -n 1");
    }

    /**
     * The script is built by string substitution and run once, on a host, an hour of boot away from
     * anybody watching. {@code sh -n} is the cheapest thing that reads it the way that host will.
     */
    @Test
    void theScriptParsesAsPosixShell() throws Exception {
        Path file = Files.createTempFile("qits-bbr", ".sh");
        Files.writeString(file, SCRIPT);
        Process sh = new ProcessBuilder("/bin/sh", "-n", file.toString())
                .redirectErrorStream(true).start();
        String output = new String(sh.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(sh.waitFor()).describedAs(output).isZero();
        Files.deleteIfExists(file);
    }

    @Test
    void theVerdictIsReadOffTheHostsOwnAnswer() {
        HostBbr.State state = HostBbr.read(List.of(
                "qits-bbr: wrote /etc/sysctl.d/90-qits-bbr.conf",
                "qits-bbr: state available=yes live=bbr conflict="));

        assertThat(state.available()).isTrue();
        assertThat(state.live()).isEqualTo("bbr");
        assertThat(state.conflicts()).isEmpty();
        assertThat(state.complete()).isTrue();
        assertThat(state.describe()).isEqualTo("congestion control bbr");
    }

    @Test
    void aKernelWithNoBbrIsNotComplete() {
        HostBbr.State state = HostBbr.read(List.of(
                "qits-bbr: state available=no live=cubic conflict="));

        assertThat(state.available()).isFalse();
        assertThat(state.complete()).isFalse();
        assertThat(state.describe()).isEqualTo("this kernel offers no bbr (live cubic)");
    }

    @Test
    void cubicStillLiveIsNotComplete() {
        HostBbr.State state = HostBbr.read(List.of(
                "qits-bbr: state available=yes live=cubic conflict="));

        assertThat(state.complete()).isFalse();
        assertThat(state.describe()).isEqualTo("congestion control cubic");
    }

    @Test
    void aConflictingFileIsNamedAndNotComplete() {
        HostBbr.State state = HostBbr.read(List.of(
                "qits-bbr: state available=yes live=bbr "
                        + "conflict=/etc/sysctl.conf,/usr/lib/sysctl.d/50-cc.conf"));

        assertThat(state.conflicts())
                .containsExactly("/etc/sysctl.conf", "/usr/lib/sysctl.d/50-cc.conf");
        assertThat(state.complete()).isFalse();
        assertThat(state.describe()).isEqualTo(
                "congestion control bbr, also set in /etc/sysctl.conf, /usr/lib/sysctl.d/50-cc.conf");
    }

    @Test
    void theLastVerdictWins() {
        HostBbr.State state = HostBbr.read(List.of(
                "qits-bbr: state available=yes live=cubic conflict=/etc/sysctl.conf",
                "qits-bbr: state available=yes live=bbr conflict="));

        assertThat(state.live()).isEqualTo("bbr");
        assertThat(state.conflicts()).isEmpty();
    }
}
