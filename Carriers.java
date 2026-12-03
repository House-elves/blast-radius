import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The libraries in between: an upgrade of Vert.x reaches Quarkus also through the Mutiny bindings and Reactive
 * Messaging, which are built on it, and code that only imports those never imports Vert.x itself.
 *
 * It merges two graphs: the repo's own build (the libraries its poms name, with their versions) and each of those
 * libraries' own dependencies (from their poms). A library that depends on the upgraded one, directly or through
 * another the repo names, carries the upgrade. Then, for the ones that depend on it directly, it reads the class files
 * in their jars, as data (nothing is loaded or run), for the classes, methods and fields of the library they use, and
 * checks each against the new version: what it no longer has would fail at run time, unless that library is upgraded
 * too. Last, it counts the files that import a carrier but not the library itself.
 */
final class Carriers {

    static final int MAX_CANDIDATES = 1500, MAX_JARS = 20, MAX_BREAKS = 8, DEPTH = 3;
    static final long MAX_POM = 2L * 1024 * 1024;
    static final Pattern LINE = Pattern.compile("^\\s*<(/?dependency|groupId|artifactId|version|[A-Za-z0-9_.-]*[vV]ersion)>\\s*([^<\\s]*)\\s*(</[^>]+>)?.*$");
    static final Pattern POM_DEP = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL);
    static final Pattern PROPERTY = Pattern.compile("<([A-Za-z0-9_.-]+)>([^<]{1,200})</\\1>");
    static final Pattern SECTION = Pattern.compile("<(dependencyManagement|build|profiles|reporting|pluginRepositories)>.*?</\\1>", Pattern.DOTALL);
    static final Set<String> OBJECT_METHODS = Set.of("m:toString()Ljava/lang/String;", "m:hashCode()I", "m:equals(Ljava/lang/Object;)Z",
            "m:getClass()Ljava/lang/Class;", "m:clone()Ljava/lang/Object;", "m:finalize()V", "m:notify()V", "m:notifyAll()V", "m:wait()V",
            "m:wait(J)V", "m:wait(JI)V");

    /** A library the repo names: its coordinates and the version its poms give it. */
    record Lib(String group, String artifact, String version) {
        String ga() {
            return group + ":" + artifact;
        }
    }

    /** A class, as its class file says: what it extends, what it has, and what it uses of other classes. */
    record Cls(String name, String superName, List<String> interfaces, Set<String> members, Set<String> classRefs, Set<String> memberRefs) {}

    private final Dependencies deps;
    private final Map<String, Set<String>> pomDeps = new HashMap<>(); // g:a:v → the g:a it depends on; cached for the PR
    private List<Lib> declared;

    Carriers(Dependencies deps) {
        this.deps = deps;
    }

    /** Adds what reaches the upgrade through other libraries to d. */
    void run(ObjectNode d, Dependencies.Bump b, Set<String> bumped, Set<String> builds, List<String> corePaths) {
        if (declared == null) declared = declared();
        // What the PR upgrades with it, like the rest of Vert.x at the same new version, carries it too, and isn't
        // counted as a library built on it: a binding for vertx-web-client reaches vertx-core through vertx-web-client.
        Set<String> with = new HashSet<>(bumped);
        for (Lib l : declared) if (l.group().equals(b.group()) && l.version().equals(b.to())) with.add(l.ga());
        List<Lib> candidates = declared.stream().filter(l -> !with.contains(l.ga())).limit(MAX_CANDIDATES).toList();
        if (candidates.isEmpty()) return;
        Analysis.say("Looking for the libraries built on " + b.ga() + " (" + candidates.size() + " the build names)...");
        readPoms(candidates);

        // The merged graph: who depends on whom among the libraries the build names, and on the upgraded one.
        Map<String, Lib> byGa = new LinkedHashMap<>();
        for (Lib l : candidates) byGa.putIfAbsent(l.ga(), l);
        Map<String, Integer> depth = new LinkedHashMap<>();
        Set<String> reached = new HashSet<>(with);
        reached.add(b.ga());
        for (int level = 1; level <= DEPTH; level++) {
            Set<String> next = new HashSet<>();
            for (Lib l : byGa.values()) {
                if (depth.containsKey(l.ga())) continue;
                Set<String> on = pomDeps.get(l.ga() + ":" + l.version());
                if (on != null && on.stream().anyMatch(reached::contains)) {
                    depth.put(l.ga(), level);
                    next.add(l.ga());
                }
            }
            if (next.isEmpty()) break;
            reached.addAll(next);
        }
        if (depth.isEmpty()) {
            d.put("carrierCount", 0);
            return;
        }
        List<Lib> carriers = depth.entrySet().stream().sorted(Map.Entry.comparingByValue()).map(e -> byGa.get(e.getKey())).toList();
        long direct = depth.values().stream().filter(v -> v == 1).count();
        d.put("carrierCount", carriers.size()).put("directCarriers", direct);
        d.set("carriers", Analysis.JSON.valueToTree(carriers.stream().limit(Dependencies.MAX_LIST).map(l -> l.artifact() + " " + l.version()).toList()));

        // What the direct ones use of the library, against what its new version has.
        Map<String, Cls> oldLib = deps.jar(b.group(), b.artifact(), b.from()), newLib = deps.jar(b.group(), b.artifact(), b.to());
        Set<String> carrierClasses = new HashSet<>();
        ArrayNode breaks = Analysis.JSON.createArrayNode();
        int checked = 0, breaking = 0;
        for (Lib l : carriers.subList(0, Math.min(MAX_JARS, carriers.size()))) {
            Map<String, Cls> jar = deps.jar(l.group(), l.artifact(), l.version());
            if (jar == null) continue;
            for (Cls c : jar.values()) if (!c.name().contains("$")) carrierClasses.add(c.name().replace('/', '.'));
            if (depth.get(l.ga()) != 1 || oldLib == null || newLib == null) continue;
            checked++;
            Set<String> gone = gone(jar, oldLib, newLib);
            if (gone.isEmpty()) continue;
            breaking++;
            breaks.addObject().put("library", l.artifact() + " " + l.version()).put("count", gone.size())
                    .set("uses", Analysis.JSON.valueToTree(gone.stream().limit(MAX_BREAKS).toList()));
        }
        d.put("carriersChecked", checked).put("carriersBreaking", breaking);
        if (oldLib == null || newLib == null) d.put("carriersUnchecked", "Couldn't read the classes of both versions, so what the libraries built on it use isn't checked.");
        d.set("carrierBreaks", breaks);

        // The repo's files that import a carrier but not the library itself: reached only through another library.
        Set<String> pkgs = Dependencies.packages(carrierClasses);
        List<String> roots = Dependencies.roots(pkgs).stream().filter(r -> r.split("\\.").length >= 3).toList();
        if (roots.isEmpty()) return;
        List<String> patterns = new ArrayList<>();
        for (String r : roots) patterns.add("import " + r + ".");
        Map<String, List<String>> imports = deps.grepLines(patterns, "*.java", "*.kt");
        Set<String> direct_ = new HashSet<>(deps.grepLines(libPatterns(d), "*.java", "*.kt").keySet());
        Set<String> main = new TreeSet<>(), modules = new TreeSet<>();
        int test = 0, core = 0;
        for (Map.Entry<String, List<String>> e : imports.entrySet()) {
            if (direct_.contains(e.getKey())) continue;
            if (e.getValue().stream().noneMatch(line -> importsOneOf(line, carrierClasses, pkgs))) continue;
            if (Analysis.kind(e.getKey()).equals("main")) {
                main.add(e.getKey());
                if (corePaths.stream().anyMatch(e.getKey()::startsWith)) core++;
            } else test++;
            modules.add(Analysis.module(e.getKey(), builds));
        }
        d.put("throughMainFiles", main.size()).put("throughTestFiles", test).put("throughCoreFiles", core).put("throughModuleCount", modules.size());
        d.set("throughMain", Analysis.JSON.valueToTree(main.stream().limit(Dependencies.MAX_LIST).toList()));
    }

    static List<String> libPatterns(ObjectNode d) {
        List<String> out = new ArrayList<>();
        d.path("packages").forEach(p -> out.add("import " + p.asText() + "."));
        d.path("packages").forEach(p -> out.add("import static " + p.asText() + "."));
        return out.isEmpty() ? List.of("\u0000none") : out;
    }

    static boolean importsOneOf(String line, Set<String> classes, Set<String> pkgs) {
        Matcher m = Dependencies.IMPORT.matcher(line);
        if (!m.matches()) return false;
        String name = m.group(2);
        if (m.group(3) != null && m.group(1) == null) return pkgs.contains(name);
        for (String n = name; n.contains("."); n = n.substring(0, n.lastIndexOf('.'))) if (classes.contains(n)) return true;
        return false;
    }

    // ---- the repo's build ----

    /** The libraries the repo's poms name with a version they give (literal or a property), at the PR's head. */
    List<Lib> declared() {
        Map<String, String> props = new HashMap<>();
        List<String[]> found = new ArrayList<>(); // group, artifact, version as written
        String text;
        try {
            text = deps.git(3, "grep", "-I", "-h", "-E", "-e", "^\\s*<(/?dependency|groupId|artifactId|version|[A-Za-z0-9_.-]*[vV]ersion)>",
                    "--", "*pom.xml");
        } catch (IOException e) {
            return List.of();
        }
        String g = null, a = null, v = null;
        boolean in = false;
        for (String l : text.split("\n")) {
            Matcher m = LINE.matcher(l);
            if (!m.matches()) continue;
            String tag = m.group(1), value = m.group(2);
            switch (tag) {
                case "dependency" -> { in = true; g = a = v = null; }
                case "/dependency" -> {
                    if (in && g != null && a != null && v != null) found.add(new String[] {g, a, v});
                    in = false;
                }
                case "groupId" -> { if (in && g == null) g = value; }
                case "artifactId" -> { if (in && a == null) a = value; }
                case "version" -> { if (in && v == null) v = value; }
                default -> { if (!in && m.group(3) != null && Dependencies.VERSION.matcher(value).matches()) props.putIfAbsent(tag, value); }
            }
        }
        Map<String, Lib> out = new LinkedHashMap<>();
        for (String[] f : found) {
            String version = f[2];
            if (version.startsWith("${") && version.endsWith("}")) version = props.get(version.substring(2, version.length() - 1));
            if (version == null || !Dependencies.VERSION.matcher(version).matches()) continue; // the repo's own, or unknown
            if (!Dependencies.COORD.matcher(f[0]).matches() || !Dependencies.COORD.matcher(f[1]).matches()) continue;
            if (f[1].endsWith("-bom") || f[1].endsWith("-parent")) continue;
            out.putIfAbsent(f[0] + ":" + f[1], new Lib(f[0], f[1], version));
        }
        return new ArrayList<>(out.values());
    }

    // ---- the libraries' own dependencies ----

    /** Reads the poms of the libraries, a few at a time, into pomDeps. */
    void readPoms(List<Lib> libs) {
        List<Lib> todo = libs.stream().filter(l -> !pomDeps.containsKey(l.ga() + ":" + l.version())).toList();
        if (todo.isEmpty()) return;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Set<String>>> futures = new ArrayList<>();
            for (Lib l : todo) futures.add(pool.submit(() -> pomDependencies(l)));
            int unread = 0;
            for (int i = 0; i < todo.size(); i++) {
                Set<String> on;
                try {
                    on = futures.get(i).get();
                } catch (Exception e) {
                    on = null;
                }
                if (on == null) unread++;
                pomDeps.put(todo.get(i).ga() + ":" + todo.get(i).version(), on == null ? Set.of() : on);
            }
            if (unread > 0) Analysis.say("  Couldn't read the pom of " + unread + " of them.");
        } finally {
            pool.shutdownNow();
        }
    }

    /** The g:a a library's pom depends on (not its tests, not what it only manages); null when it can't be read. */
    Set<String> pomDependencies(Lib l) {
        byte[] pom = Dependencies.fetch(l.group(), l.artifact(), l.version(), ".pom", MAX_POM, Duration.ofSeconds(30));
        if (pom == null) return null;
        String raw = new String(pom, java.nio.charset.StandardCharsets.UTF_8);
        // Its own properties, for a dependency it names as ${vertx.groupId}:${vertx.artifactId}.
        Map<String, String> props = new HashMap<>();
        String section = tag(raw, "properties");
        if (section != null) {
            Matcher p = PROPERTY.matcher(section);
            while (p.find()) props.putIfAbsent(p.group(1), p.group(2).strip());
        }
        String xml = SECTION.matcher(raw).replaceAll("");
        Set<String> out = new HashSet<>();
        Matcher m = POM_DEP.matcher(xml);
        while (m.find()) {
            String block = m.group(1);
            String g = tag(block, "groupId"), a = tag(block, "artifactId"), scope = tag(block, "scope");
            if (g == null || a == null || "test".equals(scope)) continue;
            if (g.equals("${project.groupId}") || g.equals("${pom.groupId}")) g = l.group();
            g = property(g, props);
            a = property(a, props);
            if (g != null && a != null) out.add(g + ":" + a);
        }
        return out;
    }

    static String property(String v, Map<String, String> props) {
        if (v.startsWith("${") && v.endsWith("}")) v = props.get(v.substring(2, v.length() - 1));
        return v == null || !Dependencies.COORD.matcher(v).matches() ? null : v;
    }

    static String tag(String block, String name) {
        int s = block.indexOf("<" + name + ">"), e = block.indexOf("</" + name + ">");
        return s < 0 || e < s ? null : block.substring(s + name.length() + 2, e).strip();
    }

    // ---- what a carrier uses of the library ----

    /** What the carrier's classes use of the old version that the new one no longer has, like io.vertx.core.Future#eventually. */
    static Set<String> gone(Map<String, Cls> carrier, Map<String, Cls> oldLib, Map<String, Cls> newLib) {
        Set<String> out = new TreeSet<>();
        for (Cls c : carrier.values()) {
            for (String ref : c.classRefs()) {
                if (oldLib.containsKey(ref) && !newLib.containsKey(ref)) out.add(ref.replace('/', '.'));
            }
            for (String ref : c.memberRefs()) {
                int hash = ref.indexOf('#');
                String owner = ref.substring(0, hash), member = ref.substring(hash + 1);
                if (!oldLib.containsKey(owner)) continue;
                if (!newLib.containsKey(owner)) {
                    out.add(owner.replace('/', '.'));
                    continue;
                }
                if (has(oldLib, owner, member) == Boolean.TRUE && has(newLib, owner, member) == Boolean.FALSE) {
                    out.add(owner.replace('/', '.') + "#" + readable(member));
                }
            }
        }
        return out;
    }

    /** Whether the class or one it extends has the member: null when it extends a class outside the jar, so it can't say. */
    static Boolean has(Map<String, Cls> lib, String owner, String member) {
        Deque<String> todo = new ArrayDeque<>(List.of(owner));
        Set<String> seen = new HashSet<>();
        boolean unsure = false;
        while (!todo.isEmpty()) {
            String n = todo.pop();
            if (!seen.add(n)) continue;
            Cls c = lib.get(n);
            if (c == null) {
                if (n.equals("java/lang/Object")) {
                    if (OBJECT_METHODS.contains(member)) return true;
                } else unsure = true;
                continue;
            }
            if (c.members().contains(member)) return true;
            if (c.superName() != null) todo.add(c.superName());
            todo.addAll(c.interfaces());
        }
        return unsure ? null : false;
    }

    /** m:eventually(Ljava/util/function/Supplier;)Lio/vertx/core/Future; as eventually(Supplier). */
    static String readable(String member) {
        String m = member.substring(2);
        int p = m.indexOf('(');
        if (member.startsWith("f:")) return m.substring(0, m.indexOf(':'));
        if (p < 0) return m;
        String params = m.substring(p + 1, m.indexOf(')'));
        List<String> types = new ArrayList<>();
        for (int i = 0; i < params.length(); ) {
            int start = i;
            while (params.charAt(i) == '[') i++;
            if (params.charAt(i) == 'L') i = params.indexOf(';', i);
            String t = params.substring(start, i + 1);
            String base = t.replace("[", "");
            base = base.startsWith("L") ? base.substring(base.lastIndexOf('/') + 1, base.length() - 1)
                    : switch (base) { case "Z" -> "boolean"; case "B" -> "byte"; case "C" -> "char"; case "S" -> "short"; case "I" -> "int";
                                      case "J" -> "long"; case "F" -> "float"; case "D" -> "double"; default -> base; };
            types.add(base + "[]".repeat(t.length() - t.replace("[", "").length()));
            i++;
        }
        return m.substring(0, p) + "(" + String.join(", ", types) + ")";
    }

    // ---- class files, read as data ----

    /** Every class in the jar, read from its class file; no class is loaded. */
    static Map<String, Cls> classes(InputStream in) throws IOException {
        Map<String, Cls> out = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(in)) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                String n = e.getName();
                if (!n.endsWith(".class") || n.startsWith("META-INF/") || n.endsWith("module-info.class") || n.endsWith("package-info.class")) continue;
                byte[] bytes = zip.readNBytes(16 * 1024 * 1024);
                try {
                    Cls c = parse(bytes);
                    out.put(c.name(), c);
                } catch (IOException | RuntimeException ignored) {
                    // a class file it can't read is left out
                }
            }
        }
        return out;
    }

    static Cls parse(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != 0xCAFEBABE) throw new IOException("not a class file");
        in.readUnsignedShort();
        in.readUnsignedShort();
        int count = in.readUnsignedShort();
        String[] utf = new String[count];
        int[] classIdx = new int[count], a = new int[count], b = new int[count], tags = new int[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            tags[i] = tag;
            switch (tag) {
                case 1 -> utf[i] = in.readUTF();
                case 3, 4 -> in.readInt();
                case 5, 6 -> { in.readLong(); i++; }
                case 7 -> classIdx[i] = in.readUnsignedShort();
                case 8, 16, 19, 20 -> in.readUnsignedShort();
                case 9, 10, 11, 12, 17, 18 -> { a[i] = in.readUnsignedShort(); b[i] = in.readUnsignedShort(); }
                case 15 -> { in.readUnsignedByte(); in.readUnsignedShort(); }
                default -> throw new IOException("unknown constant " + tag);
            }
        }
        in.readUnsignedShort();
        String name = utf[classIdx[in.readUnsignedShort()]];
        int superIdx = in.readUnsignedShort();
        String superName = superIdx == 0 ? null : utf[classIdx[superIdx]];
        List<String> interfaces = new ArrayList<>();
        for (int i = 0, n = in.readUnsignedShort(); i < n; i++) interfaces.add(utf[classIdx[in.readUnsignedShort()]]);
        Set<String> members = new HashSet<>();
        for (int kind = 0; kind < 2; kind++) {
            for (int i = 0, n = in.readUnsignedShort(); i < n; i++) {
                in.readUnsignedShort();
                String mName = utf[in.readUnsignedShort()], desc = utf[in.readUnsignedShort()];
                members.add(kind == 0 ? "f:" + mName + ":" + desc : "m:" + mName + desc);
                for (int k = 0, attrs = in.readUnsignedShort(); k < attrs; k++) {
                    in.readUnsignedShort();
                    in.skipNBytes(in.readInt() & 0xFFFFFFFFL);
                }
            }
        }
        Set<String> classRefs = new HashSet<>(), memberRefs = new HashSet<>();
        for (int i = 1; i < count; i++) {
            if (tags[i] == 7) {
                String c = utf[classIdx[i]];
                if (c != null && !c.startsWith("[") && !c.equals(name)) classRefs.add(c);
            } else if (tags[i] == 9 || tags[i] == 10 || tags[i] == 11) {
                String owner = utf[classIdx[a[i]]];
                int nat = b[i];
                if (owner == null || owner.startsWith("[")) continue;
                String mName = utf[a[nat]], desc = utf[b[nat]];
                memberRefs.add(owner + "#" + (tags[i] == 9 ? "f:" + mName + ":" + desc : "m:" + mName + desc));
            }
        }
        return new Cls(name, superName, interfaces, members, classRefs, memberRefs);
    }
}
