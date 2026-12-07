package eu.wohlben.qits.cli.bootstrap.platform;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <b>The platform's own Go modules a Go seed image resolves, and where the seed build finds them</b>
 * (qits-3155).
 * <p>
 * A Go service's committed Dockerfile downloads its modules through the platform: the registry's
 * hosted Go modules first, then qits-mirror's cache of proxy.golang.org. During a bootstrap that is
 * the live platform, or nothing. Maven seed builds solve the same problem with a file repository;
 * Go has no such thing that keeps the {@code go.sum} hashes of a published module zip, so a seed
 * build does not fetch the platform's modules at all. It points each of them, with a
 * {@code replace} directive, at the module's source at the release its {@code go.mod} pins — a
 * directory in the {@code qits-maven-seed} volume. A directory replacement is not checksummed, so
 * nothing has to rebuild the zip byte for byte. Third-party modules come from proxy.golang.org,
 * the upstream the mirror caches, the way third-party jars come from Maven Central in a seed build.
 * <p>
 * <b>The module path names the platform's domain</b> ({@code qits.<domain>/<repository>}, owner
 * ruling), and the boot's own domain may be another one. So a platform module is found by its
 * shape, never by this run's domain: {@code qits.<anything>/<repository>[/<dir>]}.
 */
public final class GoSeed {

    /** Where the module sources sit in the {@code qits-maven-seed} volume. */
    public static final String VOLUME_DIR = "go";

    /** A platform module: {@code qits.<domain>/<repository>[/<dir>]}. */
    private static final Pattern PLATFORM_MODULE =
            Pattern.compile("qits\\.[A-Za-z0-9.-]+/([A-Za-z0-9._-]+)((?:/[A-Za-z0-9._-]+)*)");

    /** The Go version the platform gives a calver release: {@code v0.YYYYMMDD.HHMMSS}. */
    private static final Pattern GO_VERSION = Pattern.compile("v0\\.(\\d{4})(\\d{4})\\.(\\d+)");

    private GoSeed() {
    }

    /**
     * One platform module a seed build resolves.
     *
     * @param path       the module path as {@code go.mod} spells it
     * @param version    the Go version {@code go.mod} requires
     * @param repository the repository the module is released from
     * @param dir        the module's directory in that repository, empty for its root
     */
    public record Module(String path, String version, String repository, String dir) {

        /** The release the version names: {@code v0.20261204.81632} is {@code 2026.1204.81632}. */
        public String release() {
            return calver(version);
        }

        /** The volume directory that holds the repository at that release. */
        public String tree() {
            return VOLUME_DIR + "/" + repository + "@" + release();
        }

        /** Where a seed build sees the module, under the mounted volume {@code mount}. */
        public String seen(String mount) {
            return mount + "/" + tree() + dir;
        }
    }

    /**
     * Every platform module a {@code go.mod} requires, direct and indirect: a tidy {@code go.mod}
     * lists every module of the build, so these are all a build resolves. A module the file
     * requires twice is named once.
     *
     * @throws IllegalStateException for a platform module whose version is no platform release
     */
    public static List<Module> modules(String goMod) {
        List<Module> modules = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        boolean block = false;
        for (String raw : goMod.split("\n")) {
            String line = raw.replaceAll("//.*", "").strip();
            if (line.isEmpty()) {
                continue;
            }
            String requirement;
            if (block) {
                if (line.equals(")")) {
                    block = false;
                    continue;
                }
                requirement = line;
            } else if (line.equals("require (")) {
                block = true;
                continue;
            } else if (line.startsWith("require ")) {
                requirement = line.substring("require ".length()).strip();
            } else {
                continue;
            }
            String[] parts = requirement.split("\\s+");
            if (parts.length < 2) {
                continue;
            }
            Matcher platform = PLATFORM_MODULE.matcher(parts[0]);
            if (!platform.matches() || !seen.add(parts[0])) {
                continue;
            }
            Module module = new Module(parts[0], parts[1], platform.group(1), platform.group(2));
            module.release();
            modules.add(module);
        }
        return List.copyOf(modules);
    }

    /** Whether a module path is a platform module: {@code qits.<domain>/<repository>[/<dir>]}. */
    public static boolean platformModule(String path) {
        return path != null && PLATFORM_MODULE.matcher(path).matches();
    }

    /**
     * The name a platform module is declared under in its {@code release.yml} — the path below
     * {@code qits.<domain>/} ({@code qits-integrations-golib}, {@code qits-eventstream-golib/outbox}).
     */
    public static String declaredName(String path) {
        return path.substring(path.indexOf('/') + 1);
    }

    /** {@link #calver} for a platform Go version, the value unchanged for any other. */
    public static String releaseOrSelf(String version) {
        return version != null && GO_VERSION.matcher(version).matches() ? calver(version) : version;
    }

    /**
     * The calver release a platform Go version names — the inverse of the owner ruling's mapping
     * ({@code 2026.1204.81632} is {@code v0.20261204.81632}: month and day padded, the time not).
     *
     * @throws IllegalStateException for a version of another shape
     */
    public static String calver(String goVersion) {
        Matcher matcher = GO_VERSION.matcher(goVersion);
        if (!matcher.matches()) {
            throw new IllegalStateException(goVersion + " is no platform release: a platform Go "
                    + "module is versioned v0.YYYYMMDD.HHMMSS, from its calver release");
        }
        return matcher.group(1) + "." + Integer.parseInt(matcher.group(2)) + "." + matcher.group(3);
    }
}
