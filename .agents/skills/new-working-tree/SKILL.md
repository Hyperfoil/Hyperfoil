---
name: new-working-tree
description: Create a git working tree (worktree) on a new branch, with its own
  Maven local repository, so builds in different working trees do not overwrite
  each other's artifacts in ~/.m2. Use when the user asks for a new working
  tree, or when builds in different working trees overwrite each other's
  artifacts in ~/.m2.
---

Every checkout builds the same SNAPSHOT version, and `mvn install` writes it to
`~/.m2`. With several working trees, the last install overwrites the others, and
a build of a single module can use code from another branch. A
`.mvn/maven.config` in the working tree gives it its own local repository. Git
ignores both that file and `.m2-local`, so nothing has to be removed before a PR.

Parameters (e.g. `@new-working-tree my_feature`):

- BRANCH (required): the name of the new branch. If missing, ask for it.
- REF (optional, default `upstream/master`): where the branch starts, in
  `<remote>/<branch>` form, e.g. `upstream/0.30.x`.

## Steps

Run from any checkout of the repository. If a command fails, stop and report the
error.

1. Create the working tree next to the main checkout. If "$WT" already exists,
   skip this step: running the skill again is safe.

       MAIN=$(git worktree list --porcelain | sed -n 's/^worktree //p' | head -1)
       WT=$(dirname "$MAIN")/worktree-$BRANCH
       git fetch "${REF%%/*}" --quiet
       git worktree add "$WT" -b "$BRANCH" "$REF"

2. Write the Maven configuration. Keep the single quotes: Maven expands these
   variables, not the shell. Maven does not expand `~` or `$HOME` in this file.

       mkdir -p "$WT/.mvn"
       printf '%s\n' \
         '-Dmaven.repo.local=${session.rootDirectory}/.m2-local' \
         '-Dmaven.repo.local.tail=${user.home}/.m2/repository' \
         > "$WT/.mvn/maven.config"

3. Check it from inside "$WT". It must print `$WT/.m2-local`:

       mvn -B -ntp -q help:evaluate -Dexpression=settings.localRepository -DforceStdout

4. Look for Hyperfoil artifacts in the shared repository:

       ls ~/.m2/repository/io/hyperfoil 2>/dev/null

   If there are any, warn the user: Maven uses these old copies for every module
   that the working tree has not installed yet. `mvn install -DskipTests` in the
   working tree avoids it. Suggest `rm -rf ~/.m2/repository/io/hyperfoil` too,
   but do not run it without asking.

Do not commit anything. At the end, print the working tree path so the user can
`cd` into it.

## Notes

- `install` writes only to `.m2-local`. Dependencies that are already in
  `~/.m2/repository` are read from there, so they are not downloaded again.
- The main checkout still installs into `~/.m2`, unless it has the same
  `.mvn/maven.config`.
- IntelliJ: check that Settings → Build Tools → Maven → Local repository shows
  the working tree path. If not, set it there.
- `git worktree remove "$WT"` also deletes `.m2-local`.
