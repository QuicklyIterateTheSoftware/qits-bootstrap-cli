package eu.wohlben.qits.cli.bootstrap.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>The event feed's reads present the bootstrap's token</b> (qits-3273): the deployed qits-events
 * checks credentials itself (qits-3260) and answers a bare read 401. Health stays bare.
 */
class EventsApiTest {

    private static final String BASE = "http://dev-qits-events:8080/events";

    private static final class Sent extends Http {
        final List<Map<String, String>> headers = new ArrayList<>();

        @Override
        public Response get(String url, Map<String, String> sent) {
            headers.add(sent);
            return new Response(200, "{\"events\":[]}");
        }
    }

    @Test
    void aPageReadPresentsTheTokenItIsGiven() {
        Sent http = new Sent();

        new EventsApi(http, BASE, () -> "Bearer t").page(null, false, 1);

        assertThat(http.headers.getFirst()).containsEntry("Authorization", "Bearer t");
    }

    @Test
    void noTokenYetIsABareReadAndHealthIsAlwaysBare() {
        Sent http = new Sent();
        EventsApi events = new EventsApi(http, BASE, () -> null);

        events.page(null, false, 1);
        new EventsApi(http, BASE, () -> "Bearer t").health();

        assertThat(http.headers).allSatisfy(sent -> assertThat(sent).isEmpty());
    }
}
