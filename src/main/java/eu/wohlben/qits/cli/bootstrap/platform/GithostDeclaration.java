package eu.wohlben.qits.cli.bootstrap.platform;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <b>What the Go git host's own {@code .config/qits/deployments.yml} says about its storage</b>
 * (qits-3155): its application name, its two databases and its repositories volume.
 * <p>
 * The seed container has to use the storage the deployer will hand its successor, or the cutover
 * starts the release on an empty database and an empty volume. The Java git host's names were
 * written into this program; the Go service's are still moving (qits-3156 gives it the plain
 * {@code qits-githost} identity, and a database that is not the Java one's), so they are read from
 * the checkout the seed image is built from, with the deployer's own rules:
 * <ul>
 *   <li>the application is {@code application:}, else the repository name;
 *   <li>{@code postgresql:<name>} with no database is {@code qits_} plus the application without
 *       {@code qits-}, dashes as underscores ({@code ResourceProvisioning.conventionDatabase});
 *   <li>a {@code private:<name>:<path>} volume is {@code <application>-<name>}.
 * </ul>
 * <b>The application has to be {@code qits-githost}</b>, and {@link #requireSeedApplication} stops
 * the boot otherwise. The seed runs the git host under that name — every seed service, the
 * bootstrap's pushes and the train's cutover address {@code <env>-qits-githost} — so a release that
 * deploys as another application would start beside the seed twin instead of replacing it.
 */
public record GithostDeclaration(String application, String database, String eventstreamDatabase,
                                 String volume, String dataPath) {

    /** Where the declaration is in the repository. */
    public static final String PATH = ".config/qits/deployments.yml";

    /**
     * @param deploymentsYml the file's content
     * @param repository     the repository name, the application when the file names none
     * @throws IllegalStateException when the file declares no database or no repositories volume
     */
    public static GithostDeclaration parse(String deploymentsYml, String repository) {
        Map<String, String> keys = new LinkedHashMap<>();
        for (String raw : deploymentsYml.split("\n")) {
            if (raw.isEmpty() || Character.isWhitespace(raw.charAt(0)) || raw.startsWith("#")) {
                continue;
            }
            int colon = raw.indexOf(':');
            if (colon > 0) {
                keys.put(raw.substring(0, colon).strip(),
                        raw.substring(colon + 1).replaceAll("\\s#.*", "").strip());
            }
        }
        String application = keys.getOrDefault("application", "");
        if (application.isEmpty()) {
            application = repository;
        }
        String database = null;
        String eventstream = null;
        for (String resource : keys.getOrDefault("resources", "").split(",")) {
            String[] parts = resource.strip().split(":");
            if (parts.length < 2 || !parts[0].equals("postgresql")) {
                continue;
            }
            String name = parts.length > 2 ? parts[2] : convention(application);
            if (parts[1].equals("db")) {
                database = name;
            } else if (parts[1].equals("eventstream")) {
                eventstream = name;
            }
        }
        String volume = null;
        String dataPath = null;
        for (String entry : keys.getOrDefault("volumes", "").split(",")) {
            String[] parts = entry.strip().split(":");
            if (parts.length == 3 && parts[0].equals("private")) {
                volume = application + "-" + parts[1];
                dataPath = parts[2];
            }
        }
        if (database == null || eventstream == null || volume == null) {
            throw new IllegalStateException(repository + "/" + PATH + " declares no "
                    + (database == null ? "postgresql:db" : eventstream == null
                    ? "postgresql:eventstream" : "private volume")
                    + ", which the seed git host is started with");
        }
        return new GithostDeclaration(application, database, eventstream, volume, dataPath);
    }

    /** The deployer's database for an unnamed resource: {@code qits-githost} is {@code qits_githost}. */
    static String convention(String application) {
        String segment = application.startsWith("qits-")
                ? application.substring("qits-".length()) : application;
        return "qits_" + segment.replace('-', '_').toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * @return this declaration, when its application is the one the seed runs the git host as
     * @throws IllegalStateException otherwise, naming qits-3156
     */
    public GithostDeclaration requireSeedApplication() {
        String expected = PlatformModel.application("githost");
        if (!expected.equals(application)) {
            throw new IllegalStateException(PlatformModel.repo("githost") + " deploys as "
                    + application + ", and a cold boot runs the git host as " + expected
                    + ": the seed twin would never be replaced. The Go githost takes the plain name"
                    + " with qits-3156; boot from a release that carries it");
        }
        return this;
    }
}
