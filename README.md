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
- **Security:** when the PR changes a build file, rgctl's OSV scan at its base and at its head, and the advisories it
  adds or removes.
- **A category and one line** on what it does, from a coding agent that reads only its title and file names.

Its tab lists the reports, the high ones and those waiting for you first. **Post comment** puts a report on its PR, as
you, after you confirm in the desk's bar; on a later commit, **Update comment** edits that same comment. Once you trust
the reports, switch on **Auto-post** in its settings and it posts them by itself at night. A PR is read again only when
it gets a new commit.

- **Reads:** your repos' open PRs and their code, through gh and git as your account. Each repo is cloned once into
  `~/.config/blast-radius/work/`, and the PR's commits are fetched there; the code is only read, never built or run.
  rgctl reads the advisories for the dependencies from [OSV](https://osv.dev). With Summary on, the coding agent reads a
  PR's title and file names, with no tools.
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
