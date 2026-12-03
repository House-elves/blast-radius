///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS info.picocli:picocli:4.7.6
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//SOURCES Config.java
//SOURCES GitHub.java
//SOURCES Analysis.java
//SOURCES Dependencies.java
//SOURCES Carriers.java
//SOURCES Report.java
//SOURCES Claude.java
//SOURCES Exec.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * blast-radius: at night, one PR at a time, what each open PR in your repos touches (where it lands, the methods it
 * changes and who calls them, new OSV advisories on its dependencies), as a report for its tab. Each report is posted
 * as a comment on its PR on your click, or by itself when AUTO_POST is on.
 */
@Command(name = "blast-radius", mixinStandardHelpOptions = true, version = "0.4.0",
        description = "Blast radius and security reports on your repos' PRs, for Elf Desk")
public class BlastRadius implements Callable<Integer> {

    static final ObjectMapper JSON = Analysis.JSON;
    static final Pattern ONE = Pattern.compile("([A-Za-z0-9-]+):([A-Za-z0-9._-]+):([0-9]{1,7})");

    @Option(names = "--night", description = "Read the PRs that changed since their last report, one at a time, and save the reports")
    boolean night;

    @Option(names = "--dry-run", description = "List the PRs it would read tonight; reads no code, saves and posts nothing")
    boolean dryRun;

    @Option(names = "--pr", paramLabel = "OWNER:NAME:NUMBER", description = "Read this one PR now and save its report")
    String pr;

    @Option(names = "--print", description = "With --pr: print the report's comment instead of saving or posting it")
    boolean print;

    @Option(names = "--action", paramLabel = "NAME", description = "For its tab: post or skip (stdin: {repo, number, sha})")
    String action;

    @Override
    public Integer call() {
        Config config;
        try {
            config = Config.load();
        } catch (IllegalStateException e) {
            System.err.println(e.getMessage());
            return 1;
        }
        String problem = config.problem();
        if (problem != null) {
            System.err.println(problem);
            return 1;
        }
        try {
            if (action != null) return action(config);
            if (pr != null) return one(config);
            if (night || dryRun) return night(config);
            System.err.println("Say --night, --dry-run or --pr");
            return 2;
        } catch (Exception e) {
            System.err.println(e.getMessage() == null ? e.toString() : e.getMessage());
            return 1;
        }
    }

    // ---- reading PRs ----

    int night(Config config) throws Exception {
        GitHub github = new GitHub(config.githubUser);
        List<JsonNode> todo = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int open = 0;
        for (String repo : config.repos) {
            List<JsonNode> prs;
            try {
                prs = github.openPrs(repo);
            } catch (IOException e) {
                errors.add(repo + ": " + e.getMessage());
                continue;
            }
            open += prs.size();
            if (!dryRun) prune(repo, prs);
            for (JsonNode p : prs) {
                JsonNode old = read(Config.report(repo, p.path("number").asInt()));
                String head = p.path("headRefOid").asText();
                // A PR is read again only when its head moved; one that failed at this head waits for a new commit.
                if (old == null || (!head.equals(old.path("sha").asText()) && !head.equals(old.path("failedSha").asText()))) {
                    ((ObjectNode) p).put("_new", old == null);
                    todo.add(p);
                }
            }
        }
        // PRs never read first, then the most recently changed.
        todo.sort(Comparator.comparing((JsonNode p) -> !p.path("_new").asBoolean())
                .thenComparing(p -> p.path("updatedAt").asText(), Comparator.reverseOrder()));
        System.out.println(open + " open PRs ready for review in " + String.join(", ", config.repos) + "; "
                + todo.size() + " changed since their last report.");
        if (dryRun) {
            todo.stream().limit(config.maxPrs).forEach(p -> System.out.println("Would read " + p.path("repository").path("nameWithOwner").asText()
                    + "#" + p.path("number").asInt() + ": " + p.path("title").asText()));
            errors.forEach(e -> System.err.println("Couldn't read " + e));
            return errors.isEmpty() ? 0 : 1;
        }
        Instant until = Instant.now().plusSeconds(config.hours * 3600L);
        int done = 0, failed = 0;
        try (FileLock lock = lock()) {
            for (JsonNode p : todo) {
                if (done + failed >= config.maxPrs || Instant.now().isAfter(until)) break;
                String repo = config.repo(p.path("repository").path("nameWithOwner").asText());
                if (read(repo, p, config, github)) done++; else failed++;
                state(config, open, todo.size() - done - failed, done, failed, errors, false);
            }
        }
        state(config, open, todo.size() - done - failed, done, failed, errors, true);
        System.out.println("Read " + done + (done == 1 ? " PR" : " PRs") + (failed > 0 ? ", " + failed + " failed" : "")
                + "; " + (todo.size() - done - failed) + " left for the next night.");
        errors.forEach(e -> System.err.println("Couldn't read " + e));
        return errors.isEmpty() || done > 0 ? 0 : 1;
    }

    int one(Config config) throws Exception {
        Matcher m = ONE.matcher(pr);
        if (!m.matches()) throw new IllegalArgumentException("Say the PR as owner:name:number");
        String repo = config.repo(m.group(1) + "/" + m.group(2));
        if (repo == null) throw new IllegalArgumentException(m.group(1) + "/" + m.group(2) + " isn't one of the repos in its settings");
        int number = Integer.parseInt(m.group(3));
        GitHub github = new GitHub(config.githubUser);
        JsonNode p = github.openPrs(repo).stream().filter(x -> x.path("number").asInt() == number).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(repo + "#" + number + " isn't an open PR ready for review"));
        if (print) {
            Analysis analysis = new Analysis(config, github, repo);
            ObjectNode facts = analysis.run(p);
            if (config.sumUp) Report.sumUp(facts, p, files(facts));
            if (config.aiEnhance) Report.enhance(facts, p, analysis.diff(), analysis.uses());
            System.out.println(Report.markdown(facts));
            return 0;
        }
        try (FileLock lock = lock()) {
            return read(repo, p, config, github) ? 0 : 1;
        }
    }

    /** Reads one PR and saves its report (posting it when AUTO_POST is on). False, with why in the report, if it failed. */
    boolean read(String repo, JsonNode p, Config config, GitHub github) throws IOException {
        int number = p.path("number").asInt();
        Path file = Config.report(repo, number);
        JsonNode old = read(file);
        ObjectNode report = JSON.createObjectNode().put("repo", repo).put("number", number).put("title", p.path("title").asText())
                .put("url", "https://github.com/" + repo + "/pull/" + number).put("author", p.path("author").path("login").asText())
                .put("at", Instant.now().toString());
        // What was posted and skipped stays, so the tab can say the posted comment is for an older commit.
        if (old != null) for (String k : List.of("posted", "skippedSha")) if (old.has(k)) report.set(k, old.get(k));
        System.out.println("Reading " + repo + "#" + number + ": " + p.path("title").asText());
        try {
            Analysis analysis = new Analysis(config, github, repo);
            ObjectNode facts = analysis.run(p);
            if (config.sumUp) Report.sumUp(facts, p, files(facts));
            if (config.aiEnhance) Report.enhance(facts, p, analysis.diff(), analysis.uses());
            report.put("sha", facts.path("sha").asText()).set("facts", facts);
            // What the tab's list shows, at the top so it reads only these fields of each report.
            // With Enhance with AI on, the list shows the tier the agent gave, when it changed it.
            report.put("tier", Report.tier(facts)).put("score", facts.path("score").asInt()).set("why", facts.path("why"));
            if (facts.has("category")) report.put("category", facts.path("category").asText()).put("summary", facts.path("summary").asText());
            if (facts.has("ai")) report.put("aiTier", facts.path("ai").path("tier").asText()).put("countedTier", facts.path("tier").asText());
            report.put("newAdvisories", facts.path("security").path("added").size());
            report.put("markdown", Report.markdown(facts));
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.toString() : e.getMessage();
            System.err.println("Couldn't read " + repo + "#" + number + ": " + why);
            if (old != null && old.has("sha")) {
                // Keep the last good report; say this head failed.
                ObjectNode keep = old.deepCopy();
                keep.put("failedSha", p.path("headRefOid").asText()).put("error", Analysis.clip(why, 500));
                write(file, keep);
            } else {
                write(file, report.put("failedSha", p.path("headRefOid").asText()).put("error", Analysis.clip(why, 500)));
            }
            return false;
        }
        write(file, report);
        System.out.println("  " + report.path("tier").asText() + " (" + report.path("facts").path("seconds").asInt() + "s)");
        if (config.autoPost) {
            try {
                post(report, github);
                write(file, report);
                System.out.println("  Posted: " + report.path("posted").path("url").asText());
            } catch (IOException e) {
                System.err.println("  Couldn't post it: " + e.getMessage());
            }
        }
        return true;
    }

    static List<String> files(ObjectNode facts) {
        List<String> out = new ArrayList<>();
        facts.path("files").forEach(f -> out.add(f.asText()));
        return out;
    }

    /** Reports of PRs that aren't open and ready any more go. */
    static void prune(String repo, List<JsonNode> open) throws IOException {
        if (!Files.isDirectory(Config.reports())) return;
        Set<Path> keep = new HashSet<>();
        open.forEach(p -> keep.add(Config.report(repo, p.path("number").asInt())));
        String prefix = repo.replace('/', '_') + "_";
        try (var list = Files.list(Config.reports())) {
            for (Path f : list.toList()) {
                String n = f.getFileName().toString();
                if (n.startsWith(prefix) && n.substring(prefix.length()).matches("\\d+\\.json") && !keep.contains(f)) Files.delete(f);
            }
        }
    }

    // ---- posting ----

    static void post(ObjectNode report, GitHub github) throws IOException {
        String url = github.postReport(report.path("repo").asText(), report.path("number").asInt(), report.path("markdown").asText());
        report.putObject("posted").put("sha", report.path("sha").asText()).put("at", Instant.now().toString()).put("url", url);
        report.remove("skippedSha");
    }

    /** --action post|skip, {repo, number, sha} on stdin: the report the tab showed, for that commit. */
    int action(Config config) throws IOException {
        JsonNode in = JSON.readTree(System.in);
        String repo = config.repo(in.path("repo").asText());
        int number = in.path("number").asInt();
        String sha = in.path("sha").asText();
        if (repo == null || number <= 0) throw new IllegalArgumentException("That PR isn't in one of the repos in its settings");
        Path file = Config.report(repo, number);
        JsonNode old = read(file);
        if (old == null || !sha.equals(old.path("sha").asText())) {
            throw new IllegalStateException("The report changed since you looked at it: look again first");
        }
        ObjectNode report = old.deepCopy();
        switch (action) {
            case "post" -> {
                GitHub github = new GitHub(config.githubUser);
                JsonNode now = github.pull(repo, number);
                if (!now.path("state").asText().equals("open")) throw new IllegalStateException(repo + "#" + number + " isn't open any more");
                post(report, github);
            }
            case "skip" -> report.put("skippedSha", sha);
            case "unskip" -> report.remove("skippedSha");
            default -> throw new IllegalArgumentException("Not an action: " + action);
        }
        write(file, report);
        System.out.println(JSON.createObjectNode().put("ok", true).set("posted", report.path("posted")));
        return 0;
    }

    // ---- files ----

    static void state(Config config, int open, int left, int done, int failed, List<String> errors, boolean finished) throws IOException {
        ObjectNode s = JSON.createObjectNode().put("at", Instant.now().toString()).put("finished", finished).put("open", open)
                .put("left", left).put("read", done).put("failed", failed).put("autoPost", config.autoPost);
        ArrayNode e = s.putArray("errors");
        errors.forEach(e::add);
        s.set("repos", JSON.valueToTree(config.repos));
        write(Config.state().resolve("night.json"), s);
    }

    /** One run at a time: they share each repo's clone. */
    static FileLock lock() throws IOException {
        Files.createDirectories(Config.work());
        FileChannel ch = FileChannel.open(Config.work().resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = ch.tryLock();
        if (lock == null) {
            ch.close();
            throw new IllegalStateException("Another run is reading a PR now. Try again when it's done.");
        }
        return lock;
    }

    static JsonNode read(Path file) {
        try {
            return Files.isRegularFile(file) ? JSON.readTree(file.toFile()) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** Written whole or not at all: the tab may read it at any moment. */
    static void write(Path file, JsonNode n) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".new");
        Files.writeString(tmp, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(n));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public static void main(String[] args) {
        System.exit(new CommandLine(new BlastRadius()).execute(args));
    }
}
