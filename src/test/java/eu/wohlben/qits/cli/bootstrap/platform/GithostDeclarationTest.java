package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Go git host's storage, read from its own deployments.yml (qits-3155). */
class GithostDeclarationTest {

    /** The deployer's rules: the convention database, an explicit one, and the private volume. */
    @Test
    void theStorageIsWhatTheDeployerWouldHandTheRelease() {
        GithostDeclaration declaration = GithostDeclaration.parse("""
                # comment
                application: qits-githost
                routes: /githost,/git
                volumes: private:data:/data
                resources: postgresql:db, postgresql:eventstream:qits_githost_go_eventstream, idp:client
                """, "qits-githost-goservice");

        assertThat(declaration).isEqualTo(new GithostDeclaration("qits-githost", "qits_githost",
                "qits_githost_go_eventstream", "qits-githost-data", "/data"));
        assertThat(declaration.requireSeedApplication()).isSameAs(declaration);
    }

    /**
     * Without {@code application:} the application is the repository, and the seed refuses it: the
     * seed runs the git host as qits-githost, and a release under another name would never replace
     * the seed twin.
     */
    @Test
    void anotherApplicationIsRefusedNamingTheCutover() {
        GithostDeclaration declaration = GithostDeclaration.parse("""
                host: githost-go
                volumes: private:data:/data
                resources: postgresql:db, postgresql:eventstream:qits_githost_goservice_eventstream, idp:client
                """, "qits-githost-goservice");

        assertThat(declaration.application()).isEqualTo("qits-githost-goservice");
        assertThat(declaration.database()).isEqualTo("qits_githost_goservice");
        assertThat(declaration.volume()).isEqualTo("qits-githost-goservice-data");
        assertThatThrownBy(declaration::requireSeedApplication)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-3156").hasMessageContaining("qits-githost-goservice");
    }

    /** A declaration the seed cannot start the service from says what is missing. */
    @Test
    void aMissingVolumeIsNamed() {
        assertThatThrownBy(() -> GithostDeclaration.parse(
                "resources: postgresql:db, postgresql:eventstream:x\n", "qits-githost-goservice"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("private volume");
    }
}
