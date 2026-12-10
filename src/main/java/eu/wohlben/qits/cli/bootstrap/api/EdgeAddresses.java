package eu.wohlben.qits.cli.bootstrap.api;

import java.net.URI;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * <b>WHERE THIS RUN DIALS A PLATFORM SERVICE, and it changes once per run.</b>
 * <p>
 * This run dials a platform service at its own alias ({@code <env>-qits-<app>:8080}) — on qits-net,
 * or on qits-private for a private application. A PUBLIC application may move onto its public
 * name {@code https://<label>.qits.<domain>} once the edge serves it, and this class is where that
 * is decided. Early in a bootstrap there is no edge to go through yet: the seed edge starts with a
 * placeholder certificate and the deployed one comes last of the seed deploys. From the moment
 * {@code names-ready} has proved the edge serves a public application's name, every call to that
 * service goes to the name instead, with the bootstrap's own bearer, and stays there for the rest
 * of the run: the switch is a LATCH. Nothing here can flip a service back, because nothing here is
 * allowed to. A private application never moves — see the last paragraph.
 * <p>
 * <b>The signal is the {@code names-ready} phase passing</b>, and only for the names it proved.
 * That phase asks the edge over HTTPS with the JVM's own trust store, at each public name, for a
 * path the service answers — a private one from a helper resolving through the resolver edge, as
 * the runner does; a pass is a certificate this program trusts and a route the edge
 * serves. Anything weaker (the edge's own health on its alias) would prove the process is up, not
 * that its certificate is real or that it routes a given name — and a name the edge does not route
 * yet would turn every call into a 404 or 503 from then on. So a service whose name the phase did
 * not prove stays on its alias even after the latch: today that is qits-deployments, which is not
 * seed-deployed and so has no public route until its own self-update at the end of the train.
 * <p>
 * <b>The domain is the one the run already has, {@code QITS_DOMAIN}.</b> Without it there is no
 * public name to build, so the latch refuses, naming the setting.
 * <p>
 * <b>Proven is not routed: only a PUBLIC application moves</b> (qits-2811). A private
 * application's public name resolves to the private edge, at an address that exists only inside
 * the WireGuard tunnel and behind the resolver edge's VIP — neither of which this run's container
 * resolves through ({@code names-ready} proves it from a helper that does) — while its wire alias
 * keeps answering on {@code qits-private}, which the
 * {@code network} phase joins. So the latch records every name {@code names-ready} proved
 * ({@link #proven}, which is what gates the host daemon's registry pushes), but {@link #base}
 * moves a label onto its public name only when the predicate it was built with says its
 * application is public ({@code PlatformModel.publicLabel}). Every latched label — ci, projects,
 * the idp, the registry — is private today, so the latch moves nothing until something public
 * needs it; the mechanism is kept for that day.
 */
public final class EdgeAddresses {

    /** The platform project's label: its applications are {@code <label>.qits.<domain>}. */
    public static final String PROJECT = "qits";

    private final Supplier<Optional<String>> domain;

    /** Whether a label's application is public, and so may move onto its public name at all. */
    private final Predicate<String> publicLabel;

    /** Null until the edge is ready; then the names it proved, and only ever more of them. */
    private Set<String> served;
    private String servedDomain;

    /**
     * @param domain      the platform's domain, read when the latch is set and not before
     * @param publicLabel whether a label's application is public: only those are ever routed
     *                    through the edge, a private one stays on its alias for the whole run
     */
    public EdgeAddresses(Supplier<Optional<String>> domain, Predicate<String> publicLabel) {
        this.domain = domain;
        this.publicLabel = publicLabel;
    }

    /** The message the latch refuses with when there is no domain to build a public name from. */
    public static String missingDomain() {
        return "QITS_DOMAIN (--domain) is not set: once the edge is ready this run dials every "
                + "platform service at https://<label>." + PROJECT + ".<domain>, and without a "
                + "domain there is no such name. Set QITS_DOMAIN to the domain the edge serves";
    }

    /**
     * <b>The edge is ready for these labels.</b> Called by {@code names-ready} once it has proved
     * each name. Idempotent and only ever widening: a label already served stays served.
     *
     * @throws IllegalStateException when no domain is configured
     */
    public synchronized void ready(Collection<String> labels) {
        String value = domain.get().map(String::strip).filter(d -> !d.isEmpty())
                .orElseThrow(() -> new IllegalStateException(missingDomain()));
        if (served == null) {
            served = new TreeSet<>();
            servedDomain = value;
        }
        served.addAll(labels);
    }

    /** Whether the latch is set — for any label at all. */
    public synchronized boolean edgeReady() {
        return served != null;
    }

    /**
     * Whether {@code names-ready} (or {@code registry-ready}) proved the edge serves this label over
     * a trusted certificate — whatever the application's exposure, so the answer to "may the host
     * daemon push to {@code registry.qits.<domain>}" rather than "where does this run dial it".
     */
    public synchronized boolean proven(String label) {
        return served != null && served.contains(label);
    }

    /**
     * Whether calls to {@code label} go through the edge now: it is {@link #proven} and its
     * application is public.
     */
    public synchronized boolean throughEdge(String label) {
        return proven(label) && publicLabel.test(label);
    }

    /**
     * The base to dial a service at: {@code internal} before the edge is ready for its label, and
     * the same path on {@code https://<label>.qits.<domain>} after — for a public application only;
     * a private one is {@code internal} for the whole run.
     *
     * @param label    the name the service publishes itself at ({@code ci}, {@code registry}, …)
     * @param internal its wire alias, path included ({@code http://dev-qits-ci:8080/ci})
     */
    public String base(String label, String internal) {
        String edgeDomain;
        synchronized (this) {
            if (!throughEdge(label)) {
                return internal;
            }
            edgeDomain = servedDomain;
        }
        return "https://" + host(label, edgeDomain) + path(internal);
    }

    /** The same, asked per call: what an API class is built with. */
    public Supplier<String> route(String label, String internal) {
        return () -> base(label, internal);
    }

    /** {@code <label>.qits.<domain>}: one application of the platform project, at the edge. */
    public static String host(String label, String domain) {
        return label + "." + PROJECT + "." + domain;
    }

    /** The path of an internal address, which the edge serves unchanged under the public name. */
    static String path(String internal) {
        String path = URI.create(internal).getRawPath();
        if (path == null || path.equals("/")) {
            return "";
        }
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }
}
