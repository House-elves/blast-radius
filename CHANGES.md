# What's new

What changed for you in each version of Blast radius, newest first. The desk shows the parts that are new when it
offers you an update.

## 0.4.0

- New: a library upgrade's blast radius now goes through the libraries built on it. For a Vert.x bump in Quarkus,
  say, it finds the Mutiny bindings, Reactive Messaging and the other libraries your build names that depend on
  Vert.x, from their poms, and counts the files that use Vert.x only through them.
- New: it reads the compiled code of the libraries built directly on it and lists what they call that the new version
  no longer has, like `Vertx#executeBlocking(Handler, Handler)`: those would fail at run time unless they're upgraded
  too. Both count towards the tier.

## 0.3.0

- New: a library upgrade, like a Dependabot bump, gets a blast radius of its own instead of just "no main code
  changes". The report lists each library it upgrades, says when it's a major upgrade, and counts the main and test
  files and modules that import it, and which of them import classes the new version no longer has. Those count
  towards the tier, so a major upgrade of a library the core uses no longer shows as low.
- To know a library's classes, it reads the names in the jars of both versions, from your local Maven repository or
  else from Maven Central. It works for Maven builds, and for any build when the PR's title says "Bump
  group:artifact from a to b".

## 0.2.0

- New: Enhance with AI, in the elf's settings. After rgctl, a coding agent reads its findings, the code that calls
  the changed methods, and the PR's code changes, and adds to the report where it sees more: it may raise or lower
  the tier (the report says from what), note callers rgctl missed, say whether a new advisory matters to this PR, and
  list what the counts miss and what to check. The list shows "Enhanced with AI" or "AI raised it from medium". It's
  off until you switch it on, because it sends the PR's code to the agent's provider and takes a minute or two more a
  PR.

## 0.1.1

- Repos is required now: the desk asks for them when you add the elf, so its first run reads PRs instead of failing with "Add the repos".

## 0.1.0

- Reads your repos' open PRs at night, one at a time, and reports each one's blast radius: where it lands, who calls
  the methods it changes, and new OSV advisories on its dependencies.
- Post comment puts a report on its PR, as you; Update comment edits it after a new commit. Auto-post does it by itself.
