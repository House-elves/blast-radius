import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * ~/.config/blast-radius/config: KEY=value lines, written by Elf Desk from the settings in elf.yaml. No secrets live
 * here: the GitHub token is read from gh's keyring for GITHUB_USER on each run.
 *
 * Next to it: reports/ (one per PR, for its tab), state/ (the last night's summary) and work/ (a clone of each repo,
 * and rgctl's index of it, while a PR is read).
 */
public class Config {

    static final Pattern REPO_NAME = Pattern.compile("[A-Za-z0-9-]+/[A-Za-z0-9._-]+");

    static Path dir() {
        return Path.of(System.getProperty("user.home"), ".config", "blast-radius");
    }

    List<String> repos;
    String githubUser;
    boolean autoPost;
    int maxPrs;
    int hours;
    String rgctl;
    boolean sumUp;
    /** Enhance with AI: the coding agent reads rgctl's findings and the code, and adds to the report where it sees more. */
    boolean aiEnhance;
    /** Where a change reaches everyone: paths that start with one of these count as the project's core. */
    List<String> corePaths;

    static Config load() {
        Path file = dir().resolve("config");
        Map<String, String> raw = new HashMap<>();
        if (Files.isRegularFile(file)) {
            try {
                for (String line : Files.readAllLines(file)) {
                    line = line.strip();
                    int eq = line.indexOf('=');
                    if (!line.startsWith("#") && eq > 0) raw.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip());
                }
            } catch (IOException e) {
                throw new IllegalStateException("Couldn't read " + file + ": " + e.getMessage());
            }
        }
        Config c = new Config();
        c.repos = Arrays.stream(raw.getOrDefault("REPOS", "").split(",")).map(String::strip)
                .filter(r -> REPO_NAME.matcher(r).matches()).toList();
        c.githubUser = raw.getOrDefault("GITHUB_USER", "");
        c.autoPost = Boolean.parseBoolean(raw.getOrDefault("AUTO_POST", "false"));
        c.maxPrs = clamp(raw.getOrDefault("MAX_PRS", "15"), 1, 200, 15);
        c.hours = clamp(raw.getOrDefault("HOURS", "5"), 1, 12, 5);
        c.rgctl = raw.getOrDefault("RGCTL", "rgctl");
        if (c.rgctl.isBlank()) c.rgctl = "rgctl";
        c.sumUp = Boolean.parseBoolean(raw.getOrDefault("SUM_UP", "true"));
        c.aiEnhance = Boolean.parseBoolean(raw.getOrDefault("AI_ENHANCE", "false"));
        c.corePaths = Arrays.stream(raw.getOrDefault("CORE_PATHS",
                "core/, independent-projects/bootstrap/, independent-projects/arc/, bom/, build-parent/, devtools/maven/")
                .split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        return c;
    }

    static int clamp(String v, int min, int max, int dflt) {
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(v.strip())));
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    /** What to do about a config it can't work with, in the desk's words; null when it's fine. */
    String problem() {
        if (githubUser.isEmpty()) return "Set your GitHub account in the Blast radius elf's settings on the desk.";
        if (repos.isEmpty()) return "Add the repos whose PRs it reads in the Blast radius elf's settings on the desk.";
        return null;
    }

    /** A repo in REPOS, by owner/name, any case; null if it isn't one. */
    String repo(String given) {
        for (String r : repos) if (r.equalsIgnoreCase(given)) return r;
        return null;
    }

    static Path reports() { return dir().resolve("reports"); }
    static Path state()   { return dir().resolve("state"); }
    static Path work()    { return dir().resolve("work"); }

    static Path report(String repo, int number) {
        return reports().resolve(repo.replace('/', '_') + "_" + number + ".json");
    }
}
