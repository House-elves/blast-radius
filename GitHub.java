import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The gh CLI, always as GITHUB_USER. The token comes from gh's own keyring (`gh auth token -u`) and is passed per
 * command as GH_TOKEN, so the elf never switches the host's active gh account. Calls run one at a time, as GitHub asks.
 */
final class GitHub {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Starts every comment the elf writes: how it finds its own comment again, to edit it instead of adding one. */
    static final String MARKER = "<!-- blast-radius-elf -->";

    private final String login;
    private String token;

    GitHub(String login) {
        this.login = login;
    }

    private static final String OPEN_PRS = """
            query($q: String!, $after: String) {
              search(query: $q, type: ISSUE, first: 50, after: $after) {
                pageInfo { hasNextPage endCursor }
                nodes { ... on PullRequest {
                  number title url isDraft headRefOid baseRefName updatedAt additions deletions changedFiles
                  author { login }
                  repository { nameWithOwner }
                  labels(first: 20) { nodes { name } }
                } }
              }
            }
            """;

    /** The repo's open PRs that are ready for review, newest change first (at most 300). */
    List<JsonNode> openPrs(String repo) throws IOException {
        List<JsonNode> out = new ArrayList<>();
        String after = null;
        for (int page = 0; page < 6; page++) {
            List<String> args = new ArrayList<>(List.of("api", "graphql", "-f", "query=" + OPEN_PRS,
                    "-f", "q=is:open is:pr draft:false sort:updated-desc repo:" + repo));
            if (after != null) args.addAll(List.of("-f", "after=" + after));
            JsonNode search = graphql(args).path("search");
            for (JsonNode n : search.path("nodes")) {
                if (n.path("number").isInt() && !n.path("isDraft").asBoolean()
                        && n.path("repository").path("nameWithOwner").asText().equalsIgnoreCase(repo)) out.add(n);
            }
            JsonNode info = search.path("pageInfo");
            String next = info.path("hasNextPage").asBoolean() ? info.path("endCursor").asText(null) : null;
            if (next == null || next.equals(after)) break;
            after = next;
        }
        return out;
    }

    /** One PR now: {state, headRefOid, isDraft, ...}. */
    JsonNode pull(String repo, int number) throws IOException {
        return JSON.readTree(gh("api", "repos/" + repo + "/pulls/" + number));
    }

    /** The id of the comment this elf wrote on the PR as GITHUB_USER, or 0 if there's none. */
    long ownComment(String repo, int number) throws IOException {
        JsonNode pages = JSON.readTree(gh("api", "--paginate", "--slurp", "repos/" + repo + "/issues/" + number + "/comments?per_page=100"));
        long found = 0;
        for (JsonNode page : pages) {
            for (JsonNode c : page) {
                if (c.path("user").path("login").asText().equalsIgnoreCase(login) && c.path("body").asText().startsWith(MARKER)) {
                    found = c.path("id").asLong();
                }
            }
        }
        return found;
    }

    // ---- the only writes: its own report comment ----

    static final Pattern REPO_PATH = Pattern.compile("[A-Za-z0-9-]+/[A-Za-z0-9._-]+");

    /**
     * Posts the report on the PR, or edits the comment it posted before: the only thing it writes to GitHub. Anything
     * that isn't one of its reports is refused before gh runs. Answers the comment's web address.
     */
    String postReport(String repo, int number, String body) throws IOException {
        if (!REPO_PATH.matcher(repo).matches() || number <= 0) throw new IOException("Not a PR: " + repo + "#" + number);
        if (!body.startsWith(MARKER) || body.length() > 60_000) throw new IOException("The Blast radius elf only posts its own reports");
        long id = ownComment(repo, number);
        String payload = JSON.writeValueAsString(Map.of("body", body));
        JsonNode res = id > 0
                ? JSON.readTree(ghStdin(payload, "api", "-X", "PATCH", "repos/" + repo + "/issues/comments/" + id, "--input", "-"))
                : JSON.readTree(ghStdin(payload, "api", "-X", "POST", "repos/" + repo + "/issues/" + number + "/comments", "--input", "-"));
        return res.path("html_url").asText("");
    }

    // ---- plumbing ----

    private JsonNode graphql(List<String> args) throws IOException {
        JsonNode res = JSON.readTree(gh(args.toArray(String[]::new)));
        JsonNode errors = res.path("errors");
        if (errors.isArray() && !errors.isEmpty() && (res.path("data").isMissingNode() || res.path("data").isNull())) {
            throw new IOException("GitHub: " + errors.path(0).path("message").asText("GraphQL error"));
        }
        return res.path("data");
    }

    private String token() throws IOException {
        if (token == null) {
            var r = Exec.run(new ProcessBuilder("gh", "auth", "token", "-u", login), 30, TimeUnit.SECONDS);
            if (r.exitCode() != 0 || r.stdout().isBlank()) {
                throw new IOException("No gh login for " + login + ". Run: gh auth login (as " + login + ")");
            }
            token = r.stdout().strip();
        }
        return token;
    }

    String gh(String... args) throws IOException {
        return ghStdin(null, args);
    }

    private synchronized String ghStdin(String stdin, String... args) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add("gh");
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("GH_TOKEN", token());
        pb.environment().put("GH_PROMPT_DISABLED", "1");
        Exec.Result r = Exec.run(pb, 2, TimeUnit.MINUTES, stdin);
        if (r.exitCode() != 0) {
            throw new IOException("gh " + String.join(" ", args.length > 3 ? List.of(args).subList(0, 3) : List.of(args))
                    + " failed: " + (r.timedOut() ? "timed out" : r.stderr().strip()));
        }
        return r.stdout();
    }

    /** For git: fetching a private repo needs the token too. */
    String tokenForGit() throws IOException {
        return token();
    }
}
