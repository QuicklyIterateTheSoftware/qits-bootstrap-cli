package eu.wohlben.qits.cli.bootstrap.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * <b>The domain's zone at Hetzner</b> (qits-2293): the RRSets labelled
 * {@code qits-exposure=<public|private>}, every page, and the one write a cold boot makes.
 * <p>
 * <b>Who writes.</b> qits-dns owns the zone (qits-3256). It runs only after the seed deploys, and
 * no edge writes records any more, so before then nothing would write the two names the boot
 * needs: {@code node.<domain>} and {@code registry.qits.<domain>}. This run creates those two
 * when they are missing ({@link #create}), in qits-dns's own shape — same label, same TTL, CNAME
 * values absolute — so qits-dns adopts them with no change. It never changes or deletes a record.
 * <p>
 * <b>Why the zone is asked rather than a resolver.</b> A lookup of a name before its record exists
 * caches NXDOMAIN for the zone's negative TTL — an hour on wohlben.eu — in the host's resolver and
 * dockerd's alike, so a correct record arriving a minute later still stalls the boot. The API
 * answers what the zone holds and caches nothing.
 * <p>
 * Same endpoint and labels as qits-edge-service's {@code acme/HetznerAddressRecords}. Hetzner is
 * no qits service, so there is no pact row for it, and the class is named off the {@code *Api}
 * pattern {@code BootstrapCallGuardTest} runs. <b>The token is a header and nothing else</b>: no
 * failure text carries it.
 */
public class HetznerZone {

    /** Hetzner Cloud's API root. */
    public static final String API = "https://api.hetzner.cloud/v1";

    /** The edge's ownership label, and its two values. */
    public static final String OWNER_LABEL = "qits-exposure";
    public static final String PUBLIC = "public";
    public static final String PRIVATE = "private";

    private static final int PAGE_SIZE = 100;

    /** qits-dns's TTL for every record it writes ({@code zone.TTL}). */
    public static final int TTL = 60;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** One RRSet: its name relative to the zone ({@code @} for the apex), its type, its values. */
    public record RrSet(String name, String type, List<String> values, int ttl) {
        public RrSet(String name, String type, List<String> values) {
            this(name, type, values, TTL);
        }
    }

    /** What one read found, or why it found nothing: {@code failure} is null on a good read. */
    public record Listing(List<RrSet> rrsets, String failure) {
        public boolean ok() {
            return failure == null;
        }
    }

    private final Http http;
    private final String api;
    private final String token;
    private final String zone;

    public HetznerZone(Http http, String token, String zone) {
        this(http, API, token, zone);
    }

    public HetznerZone(Http http, String api, String token, String zone) {
        this.http = http;
        this.api = api;
        this.token = token;
        this.zone = zone.toLowerCase(Locale.ROOT);
    }

    /** The url of one page of the RRSets labelled {@code qits-exposure=<exposure>}. */
    String page(String exposure, int page) {
        return api + "/zones/" + encode(zone) + "/rrsets?label_selector="
                + encode(OWNER_LABEL + "=" + exposure) + "&per_page=" + PAGE_SIZE + "&page=" + page;
    }

    /**
     * Every RRSet labelled {@code qits-exposure=<exposure>}, following
     * {@code meta.pagination.next_page} to the end. A refused or unreadable page is the whole
     * read's failure: half a zone would read as records missing.
     */
    public Listing labelled(String exposure) {
        List<RrSet> found = new ArrayList<>();
        int page = 1;
        while (true) {
            Http.Response answer = http.get(page(exposure, page),
                    Map.of("Authorization", "Bearer " + token, "Accept", "application/json"));
            if (!answer.ok()) {
                return new Listing(List.of(), "zones/" + zone + "/rrsets answered "
                        + answer.describe());
            }
            JsonNode body = Json.parse(answer.body());
            if (!body.path("rrsets").isArray()) {
                return new Listing(List.of(), "zones/" + zone + "/rrsets answered no rrsets list");
            }
            for (JsonNode rrset : body.path("rrsets")) {
                List<String> values = new ArrayList<>();
                rrset.path("records").forEach(record -> values.add(record.path("value").asText()));
                found.add(new RrSet(rrset.path("name").asText(), rrset.path("type").asText(),
                        List.copyOf(values), rrset.path("ttl").asInt(TTL)));
            }
            JsonNode next = body.path("meta").path("pagination").path("next_page");
            if (!next.isInt() || next.asInt() <= page) {
                return new Listing(List.copyOf(found), null);
            }
            page = next.asInt();
        }
    }

    /**
     * Creates one RRSet labelled {@code qits-exposure=<exposure>}, as qits-dns's
     * {@code Hetzner.Create} does. Hetzner answers 409 when the name and type exist already: the
     * caller reads that as "someone else's record" and changes nothing.
     *
     * @param name relative to the zone, as Hetzner names it ({@code registry.qits})
     */
    public Http.Response create(String name, String type, List<String> values, String exposure) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("name", name);
        body.put("type", type);
        body.put("ttl", TTL);
        body.putObject("labels").put(OWNER_LABEL, exposure);
        ArrayNode records = body.putArray("records");
        for (String value : values) {
            records.addObject().put("value",
                    "CNAME".equals(type) && !value.endsWith(".") ? value + "." : value);
        }
        return http.postJson(api + "/zones/" + encode(zone) + "/rrsets", body.toString(),
                Map.of("Authorization", "Bearer " + token, "Accept", "application/json"));
    }

    /** Replaces the values of one RRSet, as qits-dns's {@code Hetzner.SetRecords} does. */
    public Http.Response setRecords(String name, String type, List<String> values) {
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode records = body.putArray("records");
        values.forEach(value -> records.addObject().put("value", value));
        return http.postJson(rrset(name, type) + "/actions/set_records", body.toString(),
                Map.of("Authorization", "Bearer " + token, "Accept", "application/json"));
    }

    /** Sets one RRSet's ownership label, as qits-dns's {@code Hetzner.SetLabels} does. */
    public Http.Response setExposure(String name, String type, String exposure) {
        ObjectNode body = MAPPER.createObjectNode();
        body.putObject("labels").put(OWNER_LABEL, exposure);
        return http.putJson(rrset(name, type), body.toString(),
                Map.of("Authorization", "Bearer " + token, "Accept", "application/json"));
    }

    /** Sets one RRSet's TTL to {@link #TTL}, as qits-dns's {@code Hetzner.ChangeTTL} does. */
    public Http.Response changeTtl(String name, String type) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("ttl", TTL);
        return http.postJson(rrset(name, type) + "/actions/change_ttl", body.toString(),
                Map.of("Authorization", "Bearer " + token, "Accept", "application/json"));
    }

    /** Deletes one RRSet, as qits-dns's {@code Hetzner.Delete} does; one already gone is no error. */
    public Http.Response delete(String name, String type) {
        Http.Response answer = http.delete(rrset(name, type),
                Map.of("Authorization", "Bearer " + token, "Accept", "application/json"));
        return answer.status() == 404 ? new Http.Response(204, "") : answer;
    }

    String rrset(String name, String type) {
        return api + "/zones/" + encode(zone) + "/rrsets/" + encode(name) + "/" + encode(type);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
