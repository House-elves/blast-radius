import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What one PR touches, read from its diff and from rgctl's call graph, in a clone of the repo of its own. The PR's
 * code is only read (checked out, indexed, grepped), never built or run.
 *
 * Three parts:
 * - where it lands: the cheap signals (core paths, packaging-sensitive code, public signatures, modules, size, tests)
 *   that put it in a tier: low, medium or high;
 * - the methods it changes, and who calls them: rgctl's blast radius at the PR's base, and a count of the files that
 *   name the method, since rgctl doesn't see calls through an interface or an injected field;
 * - security: rgctl's OSV scan at the base and at the head, when the PR changes a build file, and what's new.
 */
final class Analysis {

    static final ObjectMapper JSON = new ObjectMapper();
    static final int MAX_METHODS = 8;
    static final Pattern SAFE_REF = Pattern.compile("[A-Za-z0-9._/-]{1,200}");
    static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");

    // Breaks that only show when an app is built or run as native, jlink or a jar: tests rarely catch them.
    static final Pattern PACK_PATH = Pattern.compile("native|jlink|packag|/jar/|substitut|classload|bootstrap|META-INF/services",
            Pattern.CASE_INSENSITIVE);
    static final Pattern PACK_CODE = Pattern.compile("@TargetClass|@Substitute|NativeImage|RuntimeInitialized|ReflectiveClass"
            + "|ClassLoader|ServiceLoader|jlink|GraalVM|getResource");
    static final Pattern COMMENT = Pattern.compile("^[+-]\\s*(\\*|//|/\\*|$)");
    static final Pattern PUBLIC_SIG = Pattern.compile("^-\\s*public\\s+(?!class|final class|interface|enum|record|abstract class)[^=;]*\\(");
    static final Pattern HUNK = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))?", Pattern.MULTILINE);
    static final Pattern EXT_LAYER = Pattern.compile("extensions/[^/]+/(?:[^/]+/)?(runtime|deployment|spi|runtime-spi|deployment-spi)/.*");

    private final Config config;
    private final GitHub github;
    private final String repo;
    private final Path clone;
    /** The PR's main code and build changes, clipped, for Enhance with AI; never saved. */
    private String diff = "";
    /** For Enhance with AI: each changed method's fqn, and the lines at the base that call a method of its name. Never saved. */
    private final Map<String, List<String>> uses = new LinkedHashMap<>();
    static final int USE_FILES = 8, USE_LINES = 12, USE_LINE_MAX = 200;

    Analysis(Config config, GitHub github, String repo) {
        this.config = config;
        this.github = github;
        this.repo = repo;
        this.clone = Config.work().resolve(repo.replace('/', '_'));
    }

    /** The report's facts for one PR (a GraphQL node from {@link GitHub#openPrs}); Report turns them into words. */
    ObjectNode run(JsonNode pr) throws IOException {
        int number = pr.path("number").asInt();
        String baseRef = pr.path("baseRefName").asText();
        if (!SAFE_REF.matcher(baseRef).matches() || baseRef.contains("..")) throw new IOException("Odd base branch: " + baseRef);
        long t0 = System.currentTimeMillis();
        prepare();
        say("Fetching " + repo + "#" + number + "...");
        git(15, "fetch", "--quiet", "--filter=blob:none", "--no-tags", "origin",
                "+refs/heads/" + baseRef + ":refs/remotes/origin/" + baseRef, "+refs/pull/" + number + "/head:refs/remotes/pr/" + number);
        String head = git(1, "rev-parse", "refs/remotes/pr/" + number).strip();
        String base = git(1, "merge-base", "refs/remotes/origin/" + baseRef, head).strip();
        if (!SHA.matcher(head).matches() || !SHA.matcher(base).matches()) throw new IOException("Couldn't find the PR's base");

        ObjectNode out = JSON.createObjectNode().put("repo", repo).put("number", number).put("sha", head).put("base", base);
        // ---- where it lands ----
        Set<String> builds = buildFiles(head);
        Map<String, Integer> lines = new LinkedHashMap<>(Map.of("main", 0, "test", 0, "docs", 0, "build", 0));
        Set<String> modules = new TreeSet<>(), layers = new HashSet<>(), pack = new TreeSet<>();
        List<String> core = new ArrayList<>(), buildChanged = new ArrayList<>();
        List<String[]> mainJava = new ArrayList<>(); // status, path: what may hold changed methods
        List<String> paths = new ArrayList<>();
        for (String l : git(5, "diff", "--numstat", "--no-renames", base, head).split("\n")) {
            String[] f = l.split("\t");
            if (f.length < 3) continue;
            String p = f[2];
            paths.add(p);
            int n = (f[0].equals("-") ? 0 : Integer.parseInt(f[0])) + (f[1].equals("-") ? 0 : Integer.parseInt(f[1]));
            String kind = kind(p);
            lines.merge(kind, n, Integer::sum);
            if (kind.equals("build")) buildChanged.add(p);
            if (kind.equals("main") || kind.equals("build")) {
                modules.add(module(p, builds));
                layers.add(layer(p));
                if (config.corePaths.stream().anyMatch(p::startsWith)) core.add(p);
                if ((p.endsWith(".java") || p.endsWith(".kt")) && PACK_PATH.matcher(p).find()) pack.add(p);
            }
        }
        for (String l : git(5, "diff", "--name-status", "--no-renames", base, head).split("\n")) {
            String[] f = l.split("\t");
            if (f.length >= 2 && kind(f[1]).equals("main") && f[1].endsWith(".java") && "MD".indexOf(f[0].charAt(0)) >= 0) mainJava.add(f);
        }
        int code = 0, publicSigs = 0;
        String cur = null;
        for (String l : git(5, "diff", "-U0", "--no-renames", base, head, "--", "*.java", "*.kt").split("\n")) {
            if (l.startsWith("diff --git ")) {
                int b = l.indexOf(" b/");
                cur = b > 0 ? l.substring(b + 3) : null;
                continue;
            }
            if (cur == null || !kind(cur).equals("main") || l.isEmpty() || "+-".indexOf(l.charAt(0)) < 0 || l.startsWith("+++") || l.startsWith("---")) continue;
            if (COMMENT.matcher(l).find()) continue; // javadoc, comments and blank lines don't change what it does
            code++;
            if (PACK_CODE.matcher(l).find()) pack.add(cur);
            String pkg = cur.contains("src/main/java/") ? cur.substring(cur.indexOf("src/main/java/")) : cur;
            if (PUBLIC_SIG.matcher(l).find() && !pkg.contains("/runtime/") && !pkg.contains("/internal/")) publicSigs++;
        }
        out.set("files", JSON.valueToTree(paths.stream().limit(80).toList()));
        out.put("fileCount", paths.size());
        out.set("lines", JSON.valueToTree(lines));
        out.put("code", code);
        out.set("modules", JSON.valueToTree(modules));
        out.set("core", JSON.valueToTree(core.stream().limit(10).toList()));
        out.put("coreCount", core.size());
        out.set("packaging", JSON.valueToTree(pack.stream().limit(10).toList()));
        out.put("packagingCount", pack.size());
        out.put("publicSigs", publicSigs);
        out.set("layers", JSON.valueToTree(new TreeSet<>(layers)));
        if (config.aiEnhance) diff = mainDiff(base, head);

        // ---- a dependency upgrade: which library versions it changes, and where the code uses each ----
        ArrayNode deps = buildChanged.isEmpty() ? JSON.createArrayNode()
                : new Dependencies(this, head).run(pr.path("title").asText(), base, buildChanged, builds, config.corePaths);
        out.set("dependencies", deps);
        tier(out, lines, code, modules.size(), core.size(), pack.size(), publicSigs, layers, deps);

        // ---- the methods it changes, and who calls them (rgctl, at the base) ----
        // rgctl's index is only needed for the methods and the scan: a PR of docs and tests only skips it.
        boolean index = !mainJava.isEmpty() || !buildChanged.isEmpty();
        if (index) {
            say("Indexing the base with rgctl...");
            checkout(base);
            rgctl(30, "discover", ".");
        }
        List<ObjectNode> methods = new ArrayList<>();
        for (String[] f : mainJava) methods.addAll(changedMethods(f[1], base, head));
        methods.sort(Comparator.comparing((ObjectNode m) -> m.path("name").asText().startsWith("$"))
                .thenComparing(m -> -m.path("lines").asInt()));
        out.put("changedMethods", methods.size());
        ArrayNode radius = out.putArray("methods");
        for (ObjectNode m : methods.subList(0, Math.min(MAX_METHODS, methods.size()))) {
            JsonNode br = rgctlJson(3, "blast-radius", m.path("id").asText());
            JsonNode met = br.path("metrics");
            ObjectNode r = radius.addObject().put("name", m.path("name").asText()).put("fqn", m.path("fqn").asText())
                    .put("file", m.path("file").asText());
            if (met.isObject()) {
                r.put("callers", met.path("direct_callers_count").asInt()).put("zone", met.path("impact_zone_size").asInt());
            }
            List<String> named = namedFiles(m.path("fqn").asText(), m.path("name").asText());
            r.put("namedIn", namedIn(named, m.path("name").asText(), m.path("file").asText()));
            if (config.aiEnhance) uses.put(m.path("fqn").asText(), useLines(named, m.path("name").asText()));
            m.remove("id");
        }

        // ---- security: what's new in the OSV scan, when the dependencies may have changed ----
        ObjectNode sec = out.putObject("security");
        sec.set("buildFiles", JSON.valueToTree(buildChanged.stream().limit(10).toList()));
        if (buildChanged.isEmpty()) {
            sec.put("skipped", "It changes no build file, so no dependency.");
        } else {
            say("Scanning the base's dependencies...");
            Map<String, JsonNode> before = vulns();
            say("Indexing the head with rgctl, and scanning its dependencies...");
            checkout(head);
            rgctl(30, "discover", ".");
            Map<String, JsonNode> after = vulns();
            ArrayNode added = sec.putArray("added"), fixed = sec.putArray("fixed");
            after.forEach((k, v) -> { if (!before.containsKey(k)) added.add(v); });
            before.forEach((k, v) -> { if (!after.containsKey(k)) fixed.add(v); });
            sec.put("atBase", before.size()).put("atHead", after.size());
        }
        dropIndex();
        out.put("seconds", (System.currentTimeMillis() - t0) / 1000);
        return out;
    }

    /** The main code and build changes the coding agent reads with Enhance with AI on; empty when it's off. */
    String diff() {
        return diff;
    }

    /** With Enhance with AI on, the lines that may call each changed method (see {@link #useLines}); empty when it's off. */
    Map<String, List<String>> uses() {
        return uses;
    }

    static final int DIFF_FILE_MAX = 8_000, DIFF_MAX = 60_000;

    /** The diff of its main code and build files (no tests or docs), each file and the whole clipped to stay small. */
    String mainDiff(String base, String head) throws IOException {
        StringBuilder all = new StringBuilder(), one = new StringBuilder();
        boolean keep = false;
        for (String l : git(5, "diff", "-U3", "--no-renames", "--no-color", base, head).split("\n")) {
            if (l.startsWith("diff --git ")) {
                if (keep && !addFile(all, one)) return all.append("\n… (more files left out)\n").toString();
                one.setLength(0);
                int b = l.indexOf(" b/");
                String k = b > 0 ? kind(l.substring(b + 3)) : "docs";
                keep = k.equals("main") || k.equals("build");
            }
            if (keep) one.append(l).append('\n');
        }
        if (keep) addFile(all, one);
        return all.toString();
    }

    static boolean addFile(StringBuilder all, StringBuilder one) {
        String f = one.length() <= DIFF_FILE_MAX ? one.toString() : one.substring(0, DIFF_FILE_MAX) + "\n… (the rest of this file's changes left out)\n";
        if (all.length() + f.length() > DIFF_MAX) return false;
        all.append(f);
        return true;
    }

    // ---- where it lands ----

    static String kind(String p) {
        if (p.startsWith("docs/") || p.endsWith(".adoc") || p.endsWith(".md")) return "docs";
        // A test's own pom (an integration test project) is test, not build.
        if (p.contains("/src/test/") || p.startsWith("integration-tests/") || p.startsWith("test-framework/") || p.contains("/test-framework/")) return "test";
        if (p.startsWith(".github/") || p.endsWith("pom.xml") || p.endsWith(".gradle") || p.endsWith(".gradle.kts")
                || p.endsWith("libs.versions.toml") || p.endsWith("package.json") || p.endsWith("package-lock.json") || p.endsWith("go.mod") || p.endsWith("Cargo.toml")) return "build";
        return "main";
    }

    /** The Maven or Gradle module a file is in: the nearest folder above it with a build file. */
    static String module(String p, Set<String> builds) {
        String d = p.contains("/") ? p.substring(0, p.lastIndexOf('/')) : "";
        while (!d.isEmpty() && !builds.contains(d)) d = d.contains("/") ? d.substring(0, d.lastIndexOf('/')) : "";
        return d.isEmpty() ? "." : d;
    }

    String layer(String p) {
        Matcher m = EXT_LAYER.matcher(p);
        if (m.matches()) return m.group(1);
        return config.corePaths.stream().anyMatch(p::startsWith) ? "core" : "other";
    }

    /** Folders with a pom.xml or build.gradle(.kts), at the PR's head. */
    Set<String> buildFiles(String head) throws IOException {
        Set<String> out = new HashSet<>();
        for (String p : git(5, "ls-tree", "-r", "--name-only", head).split("\n")) {
            if (p.endsWith("/pom.xml") || p.endsWith("/build.gradle") || p.endsWith("/build.gradle.kts")) out.add(p.substring(0, p.lastIndexOf('/')));
        }
        return out;
    }

    /** Where a change lands counts for more than how big it is. Tuned on 45 merged Quarkus PRs. */
    static void tier(ObjectNode out, Map<String, Integer> lines, int code, int modules, int core, int pack, int sigs, Set<String> layers,
            JsonNode deps) {
        int score = 0;
        ArrayNode why = out.putArray("why");
        int main = lines.get("main");
        if (main == 0 || code == 0) {
            why.add(main == 0 ? "no main code changes" : "only comments and javadoc change in the main code");
            score = dependencyScore(deps, why);
            out.put("score", score).put("tier", score >= 8 ? "high" : score >= 3 ? "medium" : "low");
            return;
        }
        if (core > 0) { score += 3; why.add("touches the core (" + core + (core == 1 ? " file)" : " files)")); }
        if (pack > 0) { score += 3; why.add("touches code that native, jlink or jar packaging depends on"); }
        if (sigs > 0) { score += 2; why.add("changes or removes " + sigs + " public method signature" + (sigs == 1 ? "" : "s")); }
        if (modules >= 4) { score += 2; why.add(modules + " modules"); } else if (modules >= 2) { score += 1; why.add(modules + " modules"); }
        if (main > 400) { score += 2; why.add(main + " lines of main code"); } else if (main > 100) { score += 1; why.add(main + " lines of main code"); }
        if (layers.contains("runtime")) { score += 1; why.add("an extension's runtime"); }
        if (layers.contains("spi") || layers.contains("runtime-spi") || layers.contains("deployment-spi")) { score += 1; why.add("an SPI"); }
        if (lines.get("test") == 0) { score += 1; why.add("no tests change"); }
        score += dependencyScore(deps, why);
        out.put("score", score).put("tier", score >= 8 ? "high" : score >= 3 ? "medium" : "low");
    }

    /**
     * A library upgrade reaches as far as the code that uses the library: a major version, the main code that imports
     * it (in the core most of all), and above all imports of classes the new version no longer has.
     */
    static int dependencyScore(JsonNode deps, ArrayNode why) {
        int score = 0;
        for (JsonNode d : deps) {
            String ga = d.path("ga").asText();
            String name = ga.contains(":") ? ga.substring(ga.indexOf(':') + 1) : ga;
            if (d.path("major").asBoolean()) {
                score += d.path("plugin").asBoolean() ? 1 : 2;
                why.add("a major upgrade of " + (d.path("plugin").asBoolean() ? "the build plugin " : "") + name
                        + " (" + d.path("from").asText() + " to " + d.path("to").asText() + ")");
            }
            if (d.path("plugin").asBoolean() || !d.has("mainFiles")) continue;
            int mainFiles = d.path("mainFiles").asInt(), coreFiles = d.path("coreFiles").asInt(), gone = d.path("goneFiles").asInt();
            if (mainFiles >= 10) { score += 2; why.add(mainFiles + " main files import " + name); }
            else if (mainFiles > 0) { score += 1; why.add(mainFiles + " main file" + (mainFiles == 1 ? " imports " : "s import ") + name); }
            else why.add("no main code imports " + name + (d.path("testFiles").asInt() > 0 ? ", only tests" : ""));
            if (coreFiles > 0) { score += 2; why.add(name + " is used in the core"); }
            if (d.path("moduleCount").asInt() >= 4) { score += 1; why.add(name + " is used in " + d.path("moduleCount").asInt() + " modules"); }
            if (gone > 0) {
                score += d.path("goneMainFiles").asInt() > 0 ? 4 : 2;
                why.add(gone + " file" + (gone == 1 ? " imports" : "s import") + " classes " + d.path("to").asText() + " no longer has");
            }
            // Through the libraries built on it: the code that reaches it only through them, and those that would break.
            int through = d.path("throughMainFiles").asInt(), breaking = d.path("carriersBreaking").asInt();
            if (through >= 10) { score += 2; why.add(through + " more main files reach " + name + " through libraries built on it"); }
            else if (through > 0) { score += 1; why.add(through + " more main file" + (through == 1 ? " reaches " : "s reach ") + name + " through libraries built on it"); }
            if (d.path("throughCoreFiles").asInt() > 0 && coreFiles == 0) { score += 1; why.add("the core reaches " + name + " through libraries built on it"); }
            if (breaking > 0) {
                score += 3;
                why.add(breaking + (breaking == 1 ? " library" : " libraries") + " built on " + name + " use" + (breaking == 1 ? "s" : "")
                        + " what " + d.path("to").asText() + " no longer has");
            }
        }
        return score;
    }

    // ---- methods and callers ----

    /** The methods of a main file (at the base) whose lines the PR changes, with rgctl's id for each. */
    List<ObjectNode> changedMethods(String path, String base, String head) throws IOException {
        List<int[]> ranges = new ArrayList<>();
        Matcher h = HUNK.matcher(git(5, "diff", "-U0", "--no-renames", base, head, "--", path));
        while (h.find()) {
            int a = Integer.parseInt(h.group(1)), n = h.group(2) == null ? 1 : Integer.parseInt(h.group(2));
            ranges.add(new int[] {a, a + Math.max(n, 1) - 1});
        }
        Path file = clone.resolve(path);
        if (ranges.isEmpty() || !Files.isRegularFile(file)) return List.of();
        byte[] src = Files.readAllBytes(file);
        List<ObjectNode> out = new ArrayList<>();
        for (JsonNode e : rgctlJson(3, "find", "--type", "function", "--file", "*" + path, "--limit", "2000").path("entities")) {
            if (!e.path("file").asText().endsWith(path)) continue;
            int a = lineAt(src, e.path("start_byte").asInt()), b = lineAt(src, e.path("end_byte").asInt());
            if (ranges.stream().anyMatch(r -> r[0] <= b && r[1] >= a)) {
                out.add(JSON.createObjectNode().put("id", e.path("id").asText()).put("name", e.path("name").asText())
                        .put("fqn", e.path("qualified_name").asText()).put("file", path).put("lines", b - a + 1));
            }
        }
        return out;
    }

    static int lineAt(byte[] src, int offset) {
        int line = 1;
        for (int i = 0; i < Math.min(offset, src.length); i++) if (src[i] == '\n') line++;
        return line;
    }

    /**
     * Files that name the method's class and call a method of its name (its own file when it calls it too): what grep sees, including calls rgctl misses
     * (through an injected field of that class, say). Calls through an interface the class implements it can't see.
     */
    int namedIn(List<String> files, String name, String own) {
        if (files.isEmpty()) return 0;
        int others = (int) files.stream().filter(f -> !f.equals(own)).count();
        try {
            // Its own file counts when it calls it too: more than the declaration names it.
            Path file = clone.resolve(own);
            String src = Files.isRegularFile(file) ? Files.readString(file) : "";
            int named = src.split(Pattern.quote(name + "("), -1).length - 1;
            return others + (named > 1 ? 1 : 0);
        } catch (IOException e) {
            return others;
        }
    }

    /** The files (at the base) that name the method's class and call a method of its name, its own included. */
    List<String> namedFiles(String fqn, String name) {
        String[] parts = fqn.split("[.#:]+");
        String cls = parts.length >= 2 ? parts[parts.length - 2] : "";
        if (!name.matches("[A-Za-z_][A-Za-z0-9_]*") || !cls.matches("[A-Za-z_][A-Za-z0-9_$]*")) return List.of();
        try {
            String out = git(2, "grep", "-l", "-F", "--all-match", "-e", name + "(", "-e", cls, "--", "*.java", "*.kt");
            return java.util.Arrays.stream(out.split("\n")).filter(f -> !f.isBlank()).toList();
        } catch (IOException e) {
            return List.of(); // git grep answers 1 when nothing matches
        }
    }

    /**
     * For Enhance with AI: the lines (file:line: code) in those files that call a method of its name, so the coding
     * agent can say which really call it, including through an interface or an injected bean that rgctl misses.
     */
    List<String> useLines(List<String> files, String name) {
        if (files.isEmpty()) return List.of();
        List<String> args = new ArrayList<>(List.of("grep", "-n", "-I", "-F", "-e", name + "(", "--"));
        args.addAll(files.stream().limit(USE_FILES).toList());
        try {
            return java.util.Arrays.stream(git(2, args.toArray(String[]::new)).split("\n")).filter(l -> !l.isBlank())
                    .map(l -> clip(l.replaceAll("\\s+", " "), USE_LINE_MAX)).limit(USE_LINES).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    // ---- security ----

    /** rgctl's OSV scan of the checked-out tree: what it found, by advisory and package. */
    Map<String, JsonNode> vulns() throws IOException {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        for (JsonNode r : rgctlJson(20, "vuln", "scan").path("results")) {
            String id = r.path("osv_id").asText();
            if (id.isEmpty()) continue;
            String pkg = r.path("package").path("name").asText("");
            ObjectNode v = JSON.createObjectNode().put("id", id).put("package", pkg)
                    .put("exploitability", r.path("exploitability").asText("")).put("verdict", r.path("deps_verdict").asText(""));
            Set<String> where = new LinkedHashSet<>();
            for (JsonNode p : r.path("bundled_presence").path("provenance")) {
                String s = p.asText();
                String root = clone.toString() + "/";
                if (s.startsWith(root)) where.add(s.substring(root.length()));
                if (where.size() == 3) break;
            }
            v.set("in", JSON.valueToTree(where));
            out.put(id + " " + pkg, v);
        }
        return out;
    }

    // ---- the clone and the tools ----

    /** A blobless clone of the repo, in the elf's own folder; rgctl's index of it is never committed or pushed. */
    void prepare() throws IOException {
        if (!Files.isDirectory(clone.resolve(".git"))) {
            say("Cloning " + repo + " (once; later nights only fetch)...");
            Files.createDirectories(clone.getParent());
            Exec.Result r = Exec.run(gitCmd(clone.getParent(), "clone", "--quiet", "--filter=blob:none", "--no-checkout",
                    "https://github.com/" + repo + ".git", clone.getFileName().toString()), 60, TimeUnit.MINUTES);
            if (r.exitCode() != 0) throw new IOException("Couldn't clone " + repo + ": " + (r.timedOut() ? "timed out" : r.stderr()));
            Files.writeString(clone.resolve(".git/info/exclude"), "/.rgctl/\n");
        }
    }

    void checkout(String sha) throws IOException {
        dropIndex();
        git(20, "checkout", "--quiet", "--force", "--detach", sha);
        git(5, "clean", "-ffdxq");
    }

    void dropIndex() throws IOException {
        Path idx = clone.resolve(".rgctl");
        if (!Files.exists(idx)) return;
        try (var walk = Files.walk(idx)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    ProcessBuilder gitCmd(Path dir, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null", "-c", "advice.detachedHead=false"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        // The token goes in git's environment, never its arguments (which anyone on the machine can list).
        String basic = Base64.getEncoder().encodeToString(("x-access-token:" + github.tokenForGit()).getBytes(StandardCharsets.UTF_8));
        pb.environment().put("GIT_CONFIG_COUNT", "1");
        pb.environment().put("GIT_CONFIG_KEY_0", "http.https://github.com/.extraheader");
        pb.environment().put("GIT_CONFIG_VALUE_0", "AUTHORIZATION: basic " + basic);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        return pb;
    }

    String git(int minutes, String... args) throws IOException {
        Exec.Result r = Exec.run(gitCmd(clone, args), minutes, TimeUnit.MINUTES);
        if (r.exitCode() != 0) {
            throw new IOException("git " + args[0] + " failed: " + (r.timedOut() ? "timed out" : clip(r.stderr(), 300)));
        }
        return r.stdout();
    }

    void rgctl(int minutes, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(config.rgctl));
        cmd.addAll(List.of(args));
        Exec.Result r = Exec.run(new ProcessBuilder(cmd).directory(clone.toFile()), minutes, TimeUnit.MINUTES);
        if (r.exitCode() != 0) {
            throw new IOException("rgctl " + args[0] + " failed: " + (r.timedOut() ? "timed out" : clip(r.stderr() + " " + r.stdout(), 300)));
        }
    }

    JsonNode rgctlJson(int minutes, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(config.rgctl, "-f", "json"));
        cmd.addAll(List.of(args));
        Exec.Result r = Exec.run(new ProcessBuilder(cmd).directory(clone.toFile()), minutes, TimeUnit.MINUTES);
        try {
            return JSON.readTree(r.stdout().isBlank() ? "{}" : r.stdout());
        } catch (IOException e) {
            throw new IOException("rgctl " + args[0] + " answered something that isn't JSON: " + clip(r.stderr(), 300));
        }
    }

    static String clip(String s, int max) {
        s = s.strip();
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    static void say(String s) {
        System.out.println(s);
    }
}
