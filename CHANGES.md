# What's new

What changed for you in each version of Blast radius, newest first. The desk shows the parts that are new when it
offers you an update.

## 0.1.1

- Repos is required now: the desk asks for them when you add the elf, so its first run reads PRs instead of failing with "Add the repos".

## 0.1.0

- Reads your repos' open PRs at night, one at a time, and reports each one's blast radius: where it lands, who calls
  the methods it changes, and new OSV advisories on its dependencies.
- Post comment puts a report on its PR, as you; Update comment edits it after a new commit. Auto-post does it by itself.
