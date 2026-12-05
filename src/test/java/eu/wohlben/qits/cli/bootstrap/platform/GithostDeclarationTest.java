package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Go git host's storage, read from its own deployments.yml (qits-3155). */
class GithostDeclarationTest {

    /**
     * The deployer's rules: with no {@code application:} the application is the repository, the
     * unnamed database its convention, the named one as written, and the private volume
     * {@code <application>-<name>}. The host it serves changes none of it.
     */
    @Test
    void theStorageIsWhatTheDeployerWouldHandTheRelease() {
        GithostDeclaration declaration = GithostDeclaration.parse("""
                # comment
                host: githost
                routes: /githost,/git
                volumes: private:data:/data
                resources: postgresql:db, postgresql:eventstream:qits_githost_goservice_eventstream, idp:client
                """, "qits-githost-goservice");

        assertThat(declaration).isEqualTo(new GithostDeclaration("qits-githost-goservice",
                "qits_githost_goservice", "qits_githost_goservice_eventstream",
                "qits-githost-goservice-data", "/data"));
        assertThat(declaration.requireSeedApplication()).isSameAs(declaration);
        assertThat(declaration.application()).isEqualTo(PlatformModel.application(PlatformModel.GITHOST));
    }

    /**
     * Another application is refused: the plan names the git host's phases and the seed names its
     * container after {@link PlatformModel#GITHOST} before any checkout exists, so a release under
     * another name would never replace the seed twin.
     */
    @Test
    void anotherApplicationIsRefused() {
        GithostDeclaration declaration = GithostDeclaration.parse("""
                application: qits-githost
                volumes: private:data:/data
                resources: postgresql:db, postgresql:eventstream:qits_githost_go_eventstream, idp:client
                """, "qits-githost-goservice");

        assertThat(declaration.database()).isEqualTo("qits_githost");
        assertThat(declaration.volume()).isEqualTo("qits-githost-data");
        assertThatThrownBy(declaration::requireSeedApplication)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("deploys as qits-githost,")
                .hasMessageContaining("PlatformModel.GITHOST");
    }

    /** A declaration the seed cannot start the service from says what is missing. */
    @Test
    void aMissingVolumeIsNamed() {
        assertThatThrownBy(() -> GithostDeclaration.parse(
                "resources: postgresql:db, postgresql:eventstream:x\n", "qits-githost-goservice"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("private volume");
    }
}
