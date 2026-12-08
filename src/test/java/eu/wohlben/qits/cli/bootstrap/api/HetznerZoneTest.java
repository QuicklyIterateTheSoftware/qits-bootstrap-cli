package eu.wohlben.qits.cli.bootstrap.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>The one write a cold boot makes into the zone</b> (qits-3273), in qits-dns's shape: its
 * label, its TTL and an absolute CNAME value. qits-dns then adopts the record and changes nothing.
 */
class HetznerZoneTest {

    /** Keeps every POST: its url, its body and its headers. */
    private static final class Posts extends Http {
        final List<String> urls = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        final List<Map<String, String>> headers = new ArrayList<>();

        @Override
        public Response postJson(String url, String json, Map<String, String> sent) {
            urls.add(url);
            bodies.add(json);
            headers.add(sent);
            return new Response(201, "{}");
        }
    }

    @Test
    void aCreatedRecordCarriesQitsDnsLabelAndTtlAndAnAbsoluteCname() {
        Posts http = new Posts();

        Http.Response answer = new HetznerZone(http, "https://hetzner.test/v1", "tok", "Qits-Dev.eu")
                .create("registry.qits", "CNAME", List.of("node.qits-dev.eu"), HetznerZone.PUBLIC);

        assertThat(answer.ok()).isTrue();
        assertThat(http.urls).containsExactly("https://hetzner.test/v1/zones/qits-dev.eu/rrsets");
        assertThat(Json.parse(http.bodies.getFirst())).isEqualTo(Json.parse("""
                {"name":"registry.qits","type":"CNAME","ttl":60,
                 "labels":{"qits-exposure":"public"},
                 "records":[{"value":"node.qits-dev.eu."}]}"""));
        assertThat(http.headers.getFirst()).containsEntry("Authorization", "Bearer tok");
    }

    @Test
    void anAddressRecordIsWrittenAsGiven() {
        Posts http = new Posts();

        new HetznerZone(http, "https://hetzner.test/v1", "tok", "qits-dev.eu")
                .create("node", "A", List.of("203.0.113.7"), HetznerZone.PUBLIC);

        assertThat(Json.parse(http.bodies.getFirst()).path("records").get(0).path("value").asText())
                .isEqualTo("203.0.113.7");
    }
}
