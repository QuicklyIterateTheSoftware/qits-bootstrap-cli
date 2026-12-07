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

    /**
     * <b>The provider of a golden-masters module, or null for any other module</b> (qits-3256).
     * {@code qits-<app>-golden-masters} is no repository: {@code qits artifacts publish contract}
     * packs it from the provider's {@code golden-masters/} at the provider's release, so its source
     * is the provider's tree at {@link Module#release()}. The model name is the platform's coordinate
     * rule, the same one the maven coordinate follows ({@link MavenPins#goldenMastersApp}).
     */
    public static String goldenMastersProvider(Module module) {
        return module.dir().isEmpty() ? MavenPins.goldenMastersApp(module.repository()) : null;
    }

    /**
     * <b>The shell lines that put one module's source at {@code /repo/<tree>}</b>, from the
     * release tree copied in at {@code staged}. An ordinary module is that tree. A golden-masters
     * module is what the CLI's contract packager publishes ({@code ContractPackager.go}): a
     * {@code go.mod}, one package {@code goldenmasters} that embeds the tree as {@code FS}, and the
     * provider's {@code golden-masters/}. A build replaces the module with this directory, so it
     * needs no zip and no checksum; a release without the directory stops the copy by name.
     */
    public static String installScript(Module module, String staged) {
        String tree = "/repo/" + module.tree();
        StringBuilder script = new StringBuilder("rm -rf " + tree + "\n");
        if (goldenMastersProvider(module) == null) {
            return script.append("cp -a ").append(staged).append(" ").append(tree).append("\n")
                    .toString();
        }
        return script.append("test -d ").append(staged).append("/golden-masters || { echo '")
                .append(module.path()).append(" ").append(module.version())
                .append(": the release of its provider has no golden-masters/' >&2; exit 1; }\n")
                .append("mkdir -p ").append(tree).append("\n")
                .append("cp -a ").append(staged).append("/golden-masters ").append(tree)
                .append("/golden-masters\n")
                .append("cat > ").append(tree).append("/go.mod <<'QITS_GO_EOF'\n")
                .append(goldenMastersGoMod(module.path())).append("QITS_GO_EOF\n")
                .append("cat > ").append(tree).append("/goldenmasters.go <<'QITS_GO_EOF'\n")
                .append(goldenMastersSource()).append("QITS_GO_EOF\n")
                .toString();
    }

    /** The {@code go.mod} of a golden-masters module, as the contract packager writes it. */
    static String goldenMastersGoMod(String path) {
        return "module " + path + "\n\ngo 1.18\n";
    }

    /** The one Go file of a golden-masters module, as the contract packager writes it. */
    static String goldenMastersSource() {
        return "// Package goldenmasters holds the golden masters: the files under golden-masters/, as FS.\n"
                + "// qits artifacts publish contract generated it; do not edit.\n"
                + "package goldenmasters\n\n"
                + "import \"embed\"\n\n"
                + "// FS holds golden-masters/ and every file beneath it.\n"
                + "//\n"
                + "//go:embed all:golden-masters\n"
                + "var FS embed.FS\n";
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
