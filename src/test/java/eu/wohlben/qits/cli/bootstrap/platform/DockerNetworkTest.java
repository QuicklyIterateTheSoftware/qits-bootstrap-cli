package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.cli.bootstrap.proc.ScriptedRunner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The one shared network, and the driver it is made with. A swarm service cannot attach a bridge —
 * measured — so every network this program creates is an attachable overlay, and a bridge of the
 * same name is a platform that would fail at its first service instead of here.
 */
class DockerNetworkTest {

    private static ScriptedRunner answering(String driver, ProcessResult create) {
        return new ScriptedRunner(command -> command.contains("inspect")
                ? (driver.isEmpty() ? ScriptedRunner.failed("no such network") : ScriptedRunner.ok(driver))
                : create);
    }

    @Test
    void anAbsentNetworkIsCreatedAsAnAttachableOverlay() {
        ScriptedRunner runner = answering("", ScriptedRunner.ok("f00d"));

        new Docker(runner).ensureNetwork("qits-net", null);

        assertThat(runner.argv.getLast()).containsExactly(
                "docker", "network", "create", "-d", "overlay", "--attachable", "qits-net");
    }

    @Test
    void anOverlayThatIsAlreadyThereIsAdopted() {
        ScriptedRunner runner = answering("overlay", ScriptedRunner.ok());

        new Docker(runner).ensureNetwork("qits-net", null);

        assertThat(runner.lines()).noneMatch(line -> line.contains("network create"));
    }

    /** The platform is re-bootstrapped rather than migrated, so the way out is a removal. */
    @Test
    void aBridgeOfTheSameNameStopsTheRun() {
        ScriptedRunner runner = answering("bridge", ScriptedRunner.ok());

        assertThatThrownBy(() -> new Docker(runner).ensureNetwork("qits-net", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already exists as a bridge network")
                .hasMessageContaining("docker network rm qits-net");
        assertThat(runner.lines()).noneMatch(line -> line.contains("network create"));
    }

    /** ci and the deployer ensure this network too, and whoever won the race made the same one. */
    @Test
    void aSecondCreatorInTheSameMomentIsNotAFailure() {
        ScriptedRunner runner = answering("", ScriptedRunner.failed(
                "Error response from daemon: network with name qits-net already exists"));

        new Docker(runner).ensureNetwork("qits-net", null);
    }

    @Test
    void aCreateThatFailedForAnyOtherReasonStopsTheRun() {
        ScriptedRunner runner = answering("", ScriptedRunner.failed(
                "Error response from daemon: This node is not a swarm manager"));

        assertThatThrownBy(() -> new Docker(runner).ensureNetwork("qits-net", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not a swarm manager");
    }

    // --- qits-private: the deployer's encrypted overlay (qits-2811) ------------------------------

    /**
     * Made the way qits-deployments makes it, flag for flag: attachable, encrypted from birth, on
     * the subnet the private edge's allow-list names, with the label the deployer finds it by.
     */
    @Test
    void anAbsentPrivateNetworkIsCreatedAsTheDeployersEncryptedOverlay() {
        ScriptedRunner runner = answering("", ScriptedRunner.ok("f00d"));

        new Docker(runner).ensurePrivateNetwork("qits-private", null);

        assertThat(runner.argv.getLast()).containsExactly(
                "docker", "network", "create", "-d", "overlay", "--attachable",
                "--opt", "encrypted", "--subnet", "10.231.0.0/20",
                "--label", "qits.platform.deployments.network=private", "qits-private");
    }

    /** It is the estate's network: whatever stands under that name is adopted, never recreated. */
    @Test
    void anExistingPrivateNetworkIsAdoptedWhateverItIs() {
        for (String driver : List.of("overlay", "bridge")) {
            ScriptedRunner runner = answering(driver, ScriptedRunner.ok());
            List<String> said = new java.util.ArrayList<>();

            new Docker(runner).ensurePrivateNetwork("qits-private", said::add);

            assertThat(runner.lines()).noneMatch(line -> line.contains("network create"))
                    .noneMatch(line -> line.contains("network rm"));
            assertThat(said).as(driver).hasSize(driver.equals("overlay") ? 0 : 1);
        }
    }

    /** The deployer ensures it too, and whoever won the race made the same one. */
    @Test
    void aSecondCreatorOfThePrivateNetworkIsNotAFailure() {
        ScriptedRunner runner = answering("", ScriptedRunner.failed(
                "Error response from daemon: network with name qits-private already exists"));

        new Docker(runner).ensurePrivateNetwork("qits-private", null);
    }

    @Test
    void aPrivateNetworkThatCannotBeCreatedStopsTheRun() {
        ScriptedRunner runner = answering("", ScriptedRunner.failed(
                "Error response from daemon: Pool overlaps with other one on this address space"));

        assertThatThrownBy(() -> new Docker(runner).ensurePrivateNetwork("qits-private", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("encrypted overlay network qits-private")
                .hasMessageContaining("Pool overlaps");
    }

    /** The daemon's two answers, from one docker info. */
    @Test
    void theSwarmStateIsReadWithItsControlPlane() {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok("active true"));

        assertThat(new Docker(runner).swarm()).isEqualTo(new Docker.Swarm("active", true));
        assertThat(runner.argv.getFirst()).isEqualTo(List.of("docker", "info", "--format",
                "{{.Swarm.LocalNodeState}} {{.Swarm.ControlAvailable}}"));
    }
}
