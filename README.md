<img src="https://raw.githubusercontent.com/House-elves/elf-desk/main/docs/brand/mark.svg" width="72" alt="House Elves logo: a checkmark that ends in an elf's hat">

# Blast radius

A [House Elves](https://github.com/House-elves) elf. At night, one PR at a time, it reads each open PR in the repos you
list (those ready for review) and writes a report on it:

- **Where it lands,** as a tier (low, medium, high) with its reasons: the core paths it touches, code that native, jlink
  or jar packaging depends on, public method signatures it changes or removes, how many modules, how much main code, and
  whether tests change with it.
- **Who calls the methods it changes:** [rgctl](https://github.com/rgctl/rgctl)'s call graph at the PR's base gives each
  method's direct callers and impact zone. rgctl doesn't see calls through an interface or an injected bean, so the
  report also counts the files that name the method's class and call a method of its name.
- **A library upgrade,** like a Dependabot bump, which changes no code of its own: the libraries whose versions it
  changes (from its Maven build files, or a title like "Bump group:artifact from 5.1.2 to 6.0.1"), whether it's a
  major upgrade, and where the repo uses each one: the main and test files and modules that import its packages, and
  the classes the new version no longer has that the code still imports. Its packages and classes are read from the
  jars of both versions, in your local Maven repository or from Maven Central.
- **Through the libraries built on it,** for a library like Vert.x that reaches Quarkus also through the Mutiny bindings
  and Reactive Messaging: it merges the repo's build with the libraries' own. From the poms of the libraries the
  Maven build names, it finds those that depend on the upgraded one, directly or through each other. It counts the files
  that import one of them but not the library itself, and reads the class files of those built directly on it (up to
  20) for what they call of the library that the new version no longer has: what would fail at run time unless that
  library is upgraded too. Code that reaches the library through reflection or a build plugin isn't counted, nor
  libraries a Gradle build names.
- **Security:** when the PR changes a build file, rgctl's OSV scan at its base and at its head, and the advisories it
  adds or removes.
- **A category and one line** on what it does, from a coding agent that reads only its title and file names.
- **Enhance with AI,** when you switch it on in its settings: after rgctl, a coding agent reads what the elf found,
  the lines in the repo that call each changed method, and the PR's changes to its main code and build files. Where it
  sees more, it adds to the report: it may raise or lower the tier (the report says from what), note callers rgctl
  missed or what changes for them, say whether the PR's code reaches a new advisory, and list what the counts miss and
  what a reviewer should check. rgctl's and the elf's own counts stay in the report beside it. It can be wrong.

The tier, the callers, the library's users and the security part are counted, not guessed: from the diff, rgctl, the libraries' poms and jars, and OSV. A coding agent
only writes the summary line and, with Enhance with AI on, its additions.

Its tab lists the reports, the high ones and those waiting for you first. **Post comment** puts a report on its PR, as
you, after you confirm in the desk's bar; on a later commit, **Update comment** edits that same comment. Once you trust
the reports, switch on **Auto-post** in its settings and it posts them by itself at night. A PR is read again only when
it gets a new commit.

- **Reads:** your repos' open PRs and their code, through gh and git as your account. Each repo is cloned once into
  `~/.config/blast-radius/work/`, and the PR's commits are fetched there; the code is only read, never built or run.
  rgctl reads the advisories for the dependencies from [OSV](https://osv.dev). When a PR upgrades a library, the
  elf reads the names of the classes in its old and new jars, the poms of the libraries the build names, and the class
  files of up to 20 of those built on it, from `~/.m2` or else from [Maven Central](https://repo1.maven.org/maven2/);
  nothing in them is run or saved. With Summary on, the coding agent reads a
  PR's title and file names, with no tools. With Enhance with AI on, it also reads what rgctl found, the lines that call the
  changed methods, and the PR's main code and build changes (up to about 60 KB of diff), with no tools, so the agent's
  provider sees that code.
- **Writes:** its reports in `~/.config/blast-radius/reports/`. On GitHub, only the report comment: on your click, or by
  itself with Auto-post on.

## What it needs

- `gh`, logged in as the account in its settings, and `git`.
- [rgctl](https://github.com/rgctl/rgctl/releases) on your PATH (or its path in the elf's settings). Check its release's
  checksum.
- Memory and disk for a big repo: on Quarkus, rgctl takes about 4 GB of memory while it indexes, and its clone about
  half a GB. A PR takes one to three minutes.

## Adding it

On Elf Desk, **+**, then Blast radius. Set your repos. It reads PRs at one in the morning, and once right after setup.

## Running it by hand

    mkdir -p ~/.config/blast-radius
    printf 'REPOS=quarkusio/quarkus\nGITHUB_USER=your-login\n' > ~/.config/blast-radius/config
    jbang BlastRadius.java --dry-run                                # the PRs it would read tonight
    jbang BlastRadius.java --pr quarkusio:quarkus:12345 --print     # one PR's comment, printed: saves and posts nothing
    jbang BlastRadius.java --night                                  # what it does at night
