package eu.wohlben.qits.cli.bootstrap.api;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The private probes' output (qits-2811): what the helper prints is read back into the very
 * {@link Http.Response} the helper saw, so {@code edgeServes} decides on a private answer exactly
 * as on a public one.
 */
class HttpProbeTest {

    private static final String URL = "https://system.qits.qits-dev.eu/system/api/targets/install.sh";

    @Test
    void anAnswerIsReadBackAsTheResponseItWas() {
        String line = HttpProbe.line(URL, new Http.Response(421, "Misdirected\n  Request"));

        assertThat(line).isEqualTo("421 " + URL + " Misdirected Request");
        assertThat(HttpProbe.read(List.of(line)))
                .isEqualTo(Map.of(URL, new Http.Response(421, "Misdirected Request")));
    }

    /** No answer is status 0 with its reason, and describes itself the way the phase logs it. */
    @Test
    void noAnswerKeepsItsReason() {
        String line = HttpProbe.line(URL, new Http.Response(0,
                "javax.net.ssl.SSLHandshakeException: PKIX path building failed"));

        Http.Response read = HttpProbe.read(List.of(line)).get(URL);
        assertThat(read.reached()).isFalse();
        assertThat(read.describe())
                .isEqualTo("no answer (javax.net.ssl.SSLHandshakeException: PKIX path building failed)");
    }

    /** A long body is cut, an empty one leaves no trailing field, and noise lines are passed over. */
    @Test
    void bodiesAreCutAndNoiseIsIgnored() {
        String body = "x".repeat(HttpProbe.BODY_LIMIT + 50);
        String cut = HttpProbe.line(URL, new Http.Response(200, body));
        String empty = HttpProbe.line("https://ci.qits.qits-dev.eu/ci/q/health/ready",
                new Http.Response(401, ""));

        Map<String, Http.Response> read = HttpProbe.read(List.of("$ docker run --rm …",
                "OpenJDK 64-Bit Server VM warning: something", cut, empty));

        assertThat(read).hasSize(2);
        assertThat(read.get(URL).body()).hasSize(HttpProbe.BODY_LIMIT);
        assertThat(empty).isEqualTo("401 https://ci.qits.qits-dev.eu/ci/q/health/ready");
        assertThat(read.get("https://ci.qits.qits-dev.eu/ci/q/health/ready"))
                .isEqualTo(new Http.Response(401, ""));
    }
}
