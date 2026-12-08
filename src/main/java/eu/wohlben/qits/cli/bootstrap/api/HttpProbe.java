package eu.wohlben.qits.cli.bootstrap.api;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>{@code edge-ready}'s probe of a PRIVATE host, run where the host's real dialler stands</b>
 * (qits-2811): a plain {@code main} the phase starts in a short-lived helper container on
 * {@code qits-private}, created with {@code --dns <resolver edge VIP> --dns <upstream>…} — the
 * resolvers this host's runner and every lease it starts are created with.
 * <p>
 * <b>Why a helper at all.</b> {@code system.qits.<domain>} and every other private application's
 * public name answers {@code 100.96.0.1} once the edge has written its record, an address that
 * exists only inside qits-edge-private's WireGuard interface. The one way a container on this host
 * reaches it is to resolve through the resolver edge, whose VIP answers those names with the
 * private edge's overlay address. The payload container's own resolv.conf was fixed when it was
 * created, before the resolver edge existed, so asking from this process would prove a path
 * nothing else on the host takes.
 * <p>
 * <b>Why this class, in the payload image, and not curl.</b> The payload image is the one image
 * the boot holds for certain — it is running in it — and it carries no curl. It carries this jar
 * and the JVM whose trust store every public probe has always been answered over, so a private
 * probe is asked with the same {@link Http} and the same trust store as a public one: "served"
 * means one thing on both paths. The phase runs it as
 * {@code java -cp /opt/qits/app/* eu.wohlben.qits.cli.bootstrap.api.HttpProbe <url>…} (the
 * fast-jar's application jar, which needs nothing but the JDK for this class and {@link Http}).
 * <p>
 * <b>The output is the contract</b>, written by {@link #line} and read back by {@link #read} in
 * this one class: one line per URL, {@code <status> <url> <body>}, the body on one line and cut
 * at {@link #BODY_LIMIT}. A status of {@code 0} is no answer, the body its reason — exactly an
 * {@link Http.Response}, so the phase's {@code edgeServes} rule applies unchanged. It never exits
 * non-zero for an answer it did not like: a refused host is an answer.
 */
public final class HttpProbe {

    /** Where the payload image's fast-jar keeps the application jar this class is in. */
    public static final String CLASSPATH = "/opt/qits/app/*";

    /** What a line keeps of a body: {@link Http.Response#describe} shows no more. */
    static final int BODY_LIMIT = 300;

    /**
     * Each URL's own budget. Shorter than a phase call's 30 s, because one helper asks every private
     * host in turn and the whole round is one poll of the edge-ready wait.
     */
    static final Duration TIMEOUT = Duration.ofSeconds(10);

    private HttpProbe() {
    }

    /** One line per argument, in order, on stdout. */
    public static void main(String[] args) {
        // The platform CA, handed over by the run that started this helper (qits-3273).
        PlatformTrust.add(System.getenv(PlatformTrust.ANCHORS_ENV));
        Http http = new Http(TIMEOUT);
        for (String url : args) {
            System.out.println(line(url, http.get(url, Map.of())));
        }
    }

    /** {@code <status> <url> <body>}: the body on one line and cut at {@link #BODY_LIMIT}. */
    public static String line(String url, Http.Response answer) {
        String body = answer.body() == null ? "" : answer.body().replaceAll("\\s+", " ").strip();
        if (body.length() > BODY_LIMIT) {
            body = body.substring(0, BODY_LIMIT);
        }
        return answer.status() + " " + url + (body.isEmpty() ? "" : " " + body);
    }

    /**
     * The answers in a helper's output, by URL. A line that is not one of {@link #line}'s — the
     * runner's {@code $ } echo, a JVM warning — is passed over; a URL with no line has no entry, and
     * the caller says why.
     */
    public static Map<String, Http.Response> read(List<String> output) {
        Map<String, Http.Response> answers = new LinkedHashMap<>();
        for (String raw : output) {
            String[] fields = raw.strip().split(" ", 3);
            if (fields.length < 2 || !fields[0].matches("\\d{1,3}")
                    || !fields[1].startsWith("https://")) {
                continue;
            }
            answers.put(fields[1], new Http.Response(Integer.parseInt(fields[0]),
                    fields.length == 3 ? fields[2] : ""));
        }
        return answers;
    }
}
