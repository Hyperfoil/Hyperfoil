---
name: New Working Tree
description: Create a new git working tree (worktree) on a new branch. The
  working tree gets its own Maven local repository, so builds in different
  working trees do not overwrite each other's artifacts in ~/.m2. No pom.xml
  change. Parameters are the branch name (required) and the source ref
  (optional, default upstream/master). Use when the user asks for a new
  working tree, or when builds in different working trees overwrite each
  other's artifacts in ~/.m2.
---

Create a new working tree for a branch, with its own Maven local repository.
Maven reads `.mvn/maven.config` from the project root, so a plain `mvn` in
the working tree uses it:

    -Dmaven.repo.local=${session.rootDirectory}/.m2-local
    -Dmaven.repo.local.tail=${user.home}/.m2/repository

- `install` writes only to `.m2-local` in the working tree.
- Maven reads dependencies from `~/.m2/repository` if they are there, so it
  does not download them again. Only metadata files and missing artifacts
  go to `.m2-local`.
- No project file (`pom.xml`) changes, so there is nothing to remove before
  a PR.

Parameters (e.g. `@new-working-tree my_feature`):
1. BRANCH (required): the branch name, e.g. `my_feature`. If missing, ask
   for it.
2. REF (optional, default `upstream/master`): the ref to start the new
   branch from, in `<remote>/<branch>` form, e.g. `upstream/0.30.x`.

## Steps

Run from any checkout of the repository.

1. Fetch the source ref:

       REMOTE=${REF%%/*}
       git fetch "$REMOTE" --quiet

   If the fetch fails, stop and report the error.
2. Find the working tree path. It is next to the main checkout, in a folder
   named "worktree-<branch>" (e.g. ../worktree-my_feature):

       MAIN=$(git worktree list --porcelain | sed -n 's/^worktree //p' | head -1)
       WT=$(dirname "$MAIN")/worktree-$BRANCH

   If "$WT" already exists, use it and go to step 4. Running the skill again
   is safe.
3. Create the working tree with a new branch from the source ref:

       git worktree add "$WT" -b "$BRANCH" "$REF"

   If it fails (e.g. the branch already exists, or old worktree entries),
   stop and report the git error. Let the user decide what to do.
4. Write `$WT/.mvn/maven.config`. Maven expands `${user.home}` and
   `${session.rootDirectory}` in this file, but not `~` or `$HOME`. Keep the
   single quotes, so the shell does not expand them:

       mkdir -p "$WT/.mvn"
       printf '%s\n' \
         '-Dmaven.repo.local=${session.rootDirectory}/.m2-local' \
         '-Dmaven.repo.local.tail=${user.home}/.m2/repository' \
         > "$WT/.mvn/maven.config"

5. Check Maven inside "$WT":

       mvn -B -ntp -q help:evaluate -Dexpression=settings.localRepository -DforceStdout

   It must print `$WT/.m2-local`. If not, stop and report.
6. Check for Hyperfoil artifacts in the shared repository:

       ls ~/.m2/repository/io/hyperfoil 2>/dev/null

   If it lists anything, warn the user: if a working tree has not installed
   a module yet, Maven uses the old copy from `~/.m2`. Suggest
   `rm -rf ~/.m2/repository/io/hyperfoil`, but do not run it without asking.

Do not commit anything. At the end, print the working tree path so the user
can `cd` into it.

## Notes

- All worktrees of the repository share one stash: `refs/stash` lives in the
  common git dir, so `git stash list` in any worktree shows every worktree's
  stashes. Prefer commits on the worktree's branch over stashes, and never
  drop a stash you did not create.
- Never `install` Hyperfoil into the shared `~/.m2/repository`. Every
  checkout, also the main one, needs its own `.mvn/maven.config`.
- IntelliJ: check that Settings → Build Tools → Maven → Local repository
  shows the working tree path. If not, set it there.
- `git worktree remove "$WT"` also deletes `.m2-local`. There is nothing
  else to clean.
