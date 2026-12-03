import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The blast radius of a dependency upgrade, which changes no code of its own: which library versions the PR changes,
 * and where the repo's code uses that library.
 *
 * - What it upgrades: version changes in its Maven build files (a version property, or a dependency's own version), and
 *   the PR's title when it says "Bump group:artifact from a to b", as Dependabot's and Renovate's do (so a Gradle
 *   build works too).
 * - What the library holds: the class names in the jar of each version, from the local Maven repository or else Maven
 *   Central. Only the names in the jar's index are read; nothing in it is run or saved.
 * - Where it's used: the files at the PR's head that import one of its packages, and those that import a class the new
 *   version no longer has.
 */
final class Dependencies {

    static final int MAX_ARTIFACTS = 4, MAX_LIST = 8;
    static final long MAX_JAR = 80L * 1024 * 1024;
    static final Pattern TAG = Pattern.compile("^[ +-]\\s*<([A-Za-z0-9_.-]+)>\\s*([^<${}\\s]+)\\s*</\\1>\\s*$");
    static final Pattern COORD = Pattern.compile("[A-Za-z0-9_.-]{1,120}");
    static final Pattern VERSION = Pattern.compile("[0-9][A-Za-z0-9_.+-]{0,60}");
    static final Pattern TITLE = Pattern.compile("(?i)\\bbump\\s+([A-Za-z0-9_.-]+):([A-Za-z0-9_.-]+)\\s+from\\s+v?(\\S+)\\s+to\\s+v?(\\S+)");
    static final Pattern IMPORT = Pattern.compile("^\\s*import\\s+(static\\s+)?([A-Za-z0-9_.]+?)(\\.\\*)?\\s*;?\\s*$");
    static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20)).build();

    record Bump(String group, String artifact, String from, String to, boolean plugin) {
        String ga() {
            return group + ":" + artifact;
        }
    }

    private final Analysis a;
    private final String head;

    Dependencies(Analysis analysis, String head) {
        this.a = analysis;
        this.head = head;
    }

    /** What the PR upgrades, and where each library is used; an empty list when it changes no library's version. */
    ArrayNode run(String title, String base, List<String> buildChanged, Set<String> builds, List<String> corePaths) {
        ArrayNode out = Analysis.JSON.createArrayNode();
        List<Bump> bumps = bumps(title, base, buildChanged);
        Set<String> bumped = new TreeSet<>();
        for (Bump b : bumps) bumped.add(b.ga());
        Carriers carriers = new Carriers(this);
        for (Bump b : bumps.subList(0, Math.min(MAX_ARTIFACTS, bumps.size()))) {
            Analysis.say("Looking for where " + b.ga() + " is used...");
            ObjectNode d = out.addObject().put("ga", b.ga()).put("from", b.from()).put("to", b.to())
                    .put("major", major(b.from(), b.to())).put("plugin", b.plugin());
            List<String> declared = grepFiles(List.of("<artifactId>" + b.artifact() + "</artifactId>", b.ga() + ":"),
                    "*pom.xml", "*.gradle", "*.gradle.kts", "*.toml");
            d.put("declaredIn", declared.size());
            d.set("declaredModules", Analysis.JSON.valueToTree(declared.stream().map(p -> Analysis.module(p, builds)).distinct().limit(MAX_LIST).toList()));
            if (b.plugin()) continue; // a build plugin runs in the build; the code doesn't import it

            Set<String> oldClasses = classes(b, b.from()), newClasses = classes(b, b.to());
            if (newClasses == null || newClasses.isEmpty()) {
                d.put("unread", "Couldn't read the classes in its " + b.to() + " jar, so where it's used isn't counted.");
                continue;
            }
            List<String> roots = roots(packages(newClasses));
            if (roots.isEmpty()) continue;
            d.set("packages", Analysis.JSON.valueToTree(roots.stream().limit(MAX_LIST).toList()));
            // Every import line that names one of its packages, at the PR's head.
            List<String> patterns = new ArrayList<>();
            for (String r : roots) patterns.add("import " + r + ".");
            for (String r : roots) patterns.add("import static " + r + ".");
            Map<String, List<String>> imports = grepLines(patterns, "*.java", "*.kt");
            Set<String> main = new TreeSet<>(), test = new TreeSet<>(), modules = new TreeSet<>(), core = new TreeSet<>();
            for (String f : imports.keySet()) {
                String kind = Analysis.kind(f);
                (kind.equals("main") ? main : test).add(f);
                modules.add(Analysis.module(f, builds));
                if (kind.equals("main") && corePaths.stream().anyMatch(f::startsWith)) core.add(f);
            }
            d.put("mainFiles", main.size()).put("testFiles", test.size()).put("coreFiles", core.size());
            d.set("main", Analysis.JSON.valueToTree(main.stream().limit(MAX_LIST).toList()));
            d.set("modules", Analysis.JSON.valueToTree(modules.stream().limit(MAX_LIST).toList()));
            d.put("moduleCount", modules.size());

            // What the new version no longer has, and the files that import it.
            if (oldClasses == null || oldClasses.isEmpty()) {
                d.put("unreadOld", "Couldn't read its " + b.from() + " jar, so what the upgrade removes isn't known.");
                continue;
            }
            Set<String> removed = new TreeSet<>(oldClasses);
            removed.removeAll(newClasses);
            Set<String> oldPkgs = packages(oldClasses), newPkgs = packages(newClasses);
            d.put("removedClasses", removed.size());
            Set<String> gone = new TreeSet<>(), goneIn = new TreeSet<>();
            int goneMain = 0;
            for (Map.Entry<String, List<String>> e : imports.entrySet()) {
                boolean hit = false;
                for (String line : e.getValue()) {
                    String cls = importedGone(line, oldClasses, removed, oldPkgs, newPkgs);
                    if (cls != null) {
                        gone.add(cls);
                        hit = true;
                    }
                }
                if (hit) {
                    goneIn.add(e.getKey());
                    if (Analysis.kind(e.getKey()).equals("main")) goneMain++;
                }
            }
            d.set("goneImported", Analysis.JSON.valueToTree(gone.stream().limit(MAX_LIST).toList()));
            d.put("goneImportedCount", gone.size()).put("goneFiles", goneIn.size()).put("goneMainFiles", goneMain);
            d.set("goneIn", Analysis.JSON.valueToTree(goneIn.stream().limit(MAX_LIST).toList()));
        }
        // Then what reaches it through other libraries, like the Mutiny bindings for Vert.x.
        for (int i = 0; i < out.size(); i++) {
            ObjectNode d = (ObjectNode) out.get(i);
            Bump b = bumps.get(i);
            if (b.plugin() || b.group().equals("?") || !d.has("packages")) continue;
            Set<String> skip = new TreeSet<>(bumped);
            try {
                carriers.run(d, b, skip, builds, corePaths);
            } catch (RuntimeException e) {
                System.err.println("  Couldn't follow the libraries built on " + b.ga() + ": " + Analysis.clip(String.valueOf(e), 200));
            }
        }
        return out;
    }

    // ---- what it upgrades ----

    /** The library versions the PR changes: from the title first (it names the library), then from its build files. */
    List<Bump> bumps(String title, String base, List<String> buildChanged) {
        Map<String, Bump> out = new LinkedHashMap<>();
        Matcher t = TITLE.matcher(title == null ? "" : title);
        if (t.find()) add(out, new Bump(t.group(1), t.group(2), t.group(3), t.group(4), false));
        List<String> poms = buildChanged.stream().filter(p -> p.endsWith("pom.xml")).toList();
        if (poms.isEmpty()) return new ArrayList<>(out.values());
        List<String> args = new ArrayList<>(List.of("diff", "-U8", "--no-renames", "--no-color", base, head, "--"));
        args.addAll(poms);
        String diff;
        try {
            diff = a.git(5, args.toArray(String[]::new));
        } catch (IOException e) {
            return new ArrayList<>(out.values());
        }
        Map<String, String[]> removed = new LinkedHashMap<>(); // tag → old value, group, artifact, plugin
        String group = "", artifact = "";
        boolean plugin = false;
        for (String l : diff.split("\n")) {
            if (l.startsWith("diff --git ") || l.startsWith("@@")) {
                removed.clear();
                group = artifact = "";
                plugin = false;
                continue;
            }
            if (l.startsWith("+++") || l.startsWith("---")) continue;
            if (l.contains("<plugin>")) plugin = true;
            if (l.contains("<dependency>") || l.contains("<path>")) plugin = false;
            Matcher m = TAG.matcher(l);
            if (!m.matches()) continue;
            String tag = m.group(1), value = m.group(2);
            if (tag.equals("groupId")) group = value;
            else if (tag.equals("artifactId")) artifact = value;
            if (!tag.toLowerCase().contains("version") || !VERSION.matcher(value).matches()) continue;
            if (l.charAt(0) == '-') {
                removed.put(tag, new String[] {value, group, artifact, String.valueOf(plugin)});
            } else if (l.charAt(0) == '+' && removed.containsKey(tag)) {
                String[] old = removed.remove(tag);
                if (old[0].equals(value)) continue;
                if (tag.equals("version")) {
                    if (!old[2].isEmpty()) add(out, new Bump(old[1].isEmpty() ? "?" : old[1], old[2], old[0], value, Boolean.parseBoolean(old[3])));
                } else {
                    for (String[] ga : usersOf(tag)) add(out, new Bump(ga[0], ga[1], old[0], value, ga[2].equals("plugin")));
                }
            }
        }
        return new ArrayList<>(out.values());
    }

    static void add(Map<String, Bump> out, Bump b) {
        if (!COORD.matcher(b.group()).matches() && !b.group().equals("?")) return;
        if (!COORD.matcher(b.artifact()).matches() || !VERSION.matcher(b.from()).matches() || !VERSION.matcher(b.to()).matches()) return;
        if (b.artifact().endsWith("-bom") || b.artifact().endsWith("-parent")) return; // no classes of its own
        String key = b.artifact();
        Bump had = out.get(key);
        if (had == null || had.group().equals("?")) out.put(key, b);
    }

    /** The dependencies and plugins (group, artifact, "plugin" or "dependency") whose version is ${property}, at the head. */
    List<String[]> usersOf(String property) {
        List<String[]> out = new ArrayList<>();
        Map<String, List<String>> uses = grepLines(List.of("${" + property + "}"), "*pom.xml");
        for (String file : uses.keySet()) {
            String[] lines;
            try {
                lines = a.git(2, "show", head + ":" + file).split("\n");
            } catch (IOException e) {
                continue;
            }
            for (int i = 0; i < lines.length && out.size() < 12; i++) {
                if (!lines[i].contains("${" + property + "}") || !lines[i].contains("<version>")) continue;
                int s = i;
                while (s > 0 && i - s < 20 && !lines[s].matches(".*<(dependency|plugin|path|extension)>.*")) s--;
                int e = i;
                while (e < lines.length - 1 && e - i < 20 && !lines[e].matches(".*</(dependency|plugin|path|extension)>.*")) e++;
                String g = "", art = "";
                for (int k = s; k <= e; k++) {
                    Matcher m = TAG.matcher(" " + lines[k]);
                    if (!m.matches()) continue;
                    if (m.group(1).equals("groupId") && g.isEmpty()) g = m.group(2);
                    if (m.group(1).equals("artifactId") && art.isEmpty()) art = m.group(2);
                }
                if (g.isEmpty() && lines[s].contains("<plugin>")) g = "org.apache.maven.plugins";
                if (!art.isEmpty()) out.add(new String[] {g.isEmpty() ? "?" : g, art, lines[s].contains("<plugin>") ? "plugin" : "dependency"});
            }
        }
        return out;
    }

    /** 5.1.2 to 6.0.1 is a major upgrade: the first number changes (or, below 1.0, the second). */
    static boolean major(String from, String to) {
        String[] f = from.split("[.-]"), t = to.split("[.-]");
        if (!f[0].equals(t[0])) return true;
        return f[0].equals("0") && f.length > 1 && t.length > 1 && !f[1].equals(t[1]);
    }

    // ---- what the library holds ----

    String git(int minutes, String... args) throws IOException {
        List<String> all = new ArrayList<>(List.of(args));
        // A grep reads the PR's head, not the working tree.
        if (all.get(0).equals("grep")) all.add(all.indexOf("--"), head);
        return a.git(minutes, all.toArray(String[]::new));
    }

    private final Map<String, Map<String, Carriers.Cls>> jars = new LinkedHashMap<>();

    /** Every class in the artifact's jar of that version, read from its class files; null when it can't be read. */
    Map<String, Carriers.Cls> jar(String group, String artifact, String version) {
        String key = group + ":" + artifact + ":" + version;
        if (jars.containsKey(key)) return jars.get(key);
        Map<String, Carriers.Cls> out = null;
        try (InputStream in = open(group, artifact, version, ".jar", MAX_JAR, Duration.ofMinutes(3))) {
            if (in != null) out = Carriers.classes(in);
        } catch (IOException e) {
            System.err.println("  Couldn't read " + key + ": " + Analysis.clip(String.valueOf(e.getMessage()), 200));
        }
        if (jars.size() > 30) jars.clear(); // keep only a few in memory
        jars.put(key, out);
        return out;
    }

    /** A file of the artifact (".pom", ".jar"), whole; null when it can't be read. */
    static byte[] fetch(String group, String artifact, String version, String ext, long max, Duration timeout) {
        try (InputStream in = open(group, artifact, version, ext, max, timeout)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    /** From the local Maven repository, or else Maven Central; null when neither has it. Stops past max bytes. */
    static InputStream open(String group, String artifact, String version, String ext, long max, Duration timeout) throws IOException {
        if (!COORD.matcher(group).matches() || !COORD.matcher(artifact).matches() || !VERSION.matcher(version).matches()) return null;
        String rel = group.replace('.', '/') + "/" + artifact + "/" + version + "/" + artifact + "-" + version + ext;
        if (rel.contains("..")) return null;
        Path local = Path.of(System.getProperty("user.home"), ".m2", "repository").resolve(rel);
        if (Files.isRegularFile(local)) return Files.size(local) <= max ? Files.newInputStream(local) : null;
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://repo1.maven.org/maven2/" + rel)).timeout(timeout)
                .header("User-Agent", "blast-radius-elf").GET().build();
        try {
            HttpResponse<InputStream> r = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (r.statusCode() != 200) {
                r.body().close();
                return null;
            }
            return new Capped(r.body(), max);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** The top-level class names in the artifact's jar of that version; null when it can't be read. */
    Set<String> classes(Bump b, String version) {
        if (b.group().equals("?")) return null;
        String rel = b.group().replace('.', '/') + "/" + b.artifact() + "/" + version + "/" + b.artifact() + "-" + version + ".jar";
        if (rel.contains("..")) return null;
        Path local = Path.of(System.getProperty("user.home"), ".m2", "repository").resolve(rel);
        try {
            if (Files.isRegularFile(local) && Files.size(local) <= MAX_JAR) {
                try (InputStream in = Files.newInputStream(local)) {
                    return names(in);
                }
            }
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://repo1.maven.org/maven2/" + rel)).timeout(Duration.ofMinutes(3))
                    .header("User-Agent", "blast-radius-elf").GET().build();
            HttpResponse<InputStream> r = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = r.body()) {
                if (r.statusCode() != 200) return null;
                return names(new Capped(in, MAX_JAR));
            }
        } catch (IOException e) {
            System.err.println("  Couldn't read " + b.ga() + " " + version + ": " + Analysis.clip(String.valueOf(e.getMessage()), 200));
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** The jar's top-level classes, by name only: no class in it is loaded. */
    static Set<String> names(InputStream in) throws IOException {
        Set<String> out = new TreeSet<>();
        try (ZipInputStream zip = new ZipInputStream(in)) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                String n = e.getName();
                if (!n.endsWith(".class") || n.startsWith("META-INF/") || n.contains("$") || n.endsWith("module-info.class")
                        || n.endsWith("package-info.class")) continue;
                out.add(n.substring(0, n.length() - 6).replace('/', '.'));
            }
        }
        return out;
    }

    /** Stops reading a jar from the web past MAX_JAR. */
    static final class Capped extends FilterInputStream {
        long read;
        final long max;

        Capped(InputStream in, long max) {
            super(in);
            this.max = max;
        }

        @Override
        public int read() throws IOException {
            int c = super.read();
            if (c >= 0 && ++read > max) throw new IOException("the file is bigger than " + max / 1024 / 1024 + " MB");
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0 && (read += n) > max) throw new IOException("the file is bigger than " + max / 1024 / 1024 + " MB");
            return n;
        }
    }

    static Set<String> packages(Set<String> classes) {
        Set<String> out = new TreeSet<>();
        for (String c : classes) if (c.contains(".")) out.add(c.substring(0, c.lastIndexOf('.')));
        return out;
    }

    /**
     * The fewest package starts that cover all its packages: groovy.lang and groovy.util are under groovy, and
     * org.codehaus.groovy.ast and .control under org.codehaus.groovy (a shared parent of three or more parts).
     */
    static List<String> roots(Set<String> pkgs) {
        Set<String> roots = new TreeSet<>();
        for (String p : pkgs) if (pkgs.stream().noneMatch(o -> !o.equals(p) && p.startsWith(o + "."))) roots.add(p);
        Map<String, Integer> parents = new LinkedHashMap<>();
        for (String r : roots) if (r.split("\\.").length > 3) parents.merge(r.substring(0, r.lastIndexOf('.')), 1, Integer::sum);
        Set<String> out = new TreeSet<>();
        for (String r : roots) {
            String parent = r.contains(".") ? r.substring(0, r.lastIndexOf('.')) : "";
            out.add(parents.getOrDefault(parent, 0) >= 2 ? parent : r);
        }
        Set<String> min = new LinkedHashSet<>();
        for (String r : out) if (out.stream().noneMatch(o -> !o.equals(r) && r.startsWith(o + "."))) min.add(r);
        return new ArrayList<>(min);
    }

    /** The class (or package, for a wildcard) an import line names, when the new version no longer has it. */
    static String importedGone(String line, Set<String> oldClasses, Set<String> removed, Set<String> oldPkgs, Set<String> newPkgs) {
        Matcher m = IMPORT.matcher(line);
        if (!m.matches()) return null;
        String name = m.group(2);
        boolean isStatic = m.group(1) != null, wildcard = m.group(3) != null;
        if (wildcard && !isStatic) return oldPkgs.contains(name) && !newPkgs.contains(name) ? name + ".*" : null;
        // An import names a class, a nested class (a.b.Outer.Inner) or, static, a member: the longest start that's a class.
        for (String n = name; n.contains("."); n = n.substring(0, n.lastIndexOf('.'))) {
            if (oldClasses.contains(n)) return removed.contains(n) ? n : null;
        }
        return null;
    }

    // ---- where it's used ----

    /** The files at the PR's head with a line that holds one of the strings, and those lines. */
    Map<String, List<String>> grepLines(List<String> strings, String... globs) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        List<String> args = new ArrayList<>(List.of("grep", "-I", "-F"));
        for (String s : strings) args.addAll(List.of("-e", s));
        args.add(head);
        args.add("--");
        args.addAll(List.of(globs));
        String text;
        try {
            text = a.git(3, args.toArray(String[]::new));
        } catch (IOException e) {
            return out; // git grep answers 1 when nothing matches
        }
        String prefix = head + ":";
        for (String l : text.split("\n")) {
            if (!l.startsWith(prefix)) continue;
            int c = l.indexOf(':', prefix.length());
            if (c < 0) continue;
            out.computeIfAbsent(l.substring(prefix.length(), c), k -> new ArrayList<>()).add(l.substring(c + 1));
        }
        return out;
    }

    List<String> grepFiles(List<String> strings, String... globs) {
        return new ArrayList<>(grepLines(strings, globs).keySet());
    }
}
