---
name: New Working Tree
description: Create a new git working tree (worktree) on a new branch and set
  a branch-scoped Maven version inside it, so builds from different working
  trees never overwrite each other's artifacts in ~/.m2. The new branch and
  the base version come from a source ref (default upstream/master).
  Parameters are the branch name (required) and the source ref (optional).
  Use when the user mentions a new working tree, worktree builds clobbering
  ~/.m2, or isolating snapshot versions between checkouts.
---

Create a new working tree for a branch and rename its Maven project version
so it cannot collide with other checkouts of the same project (git working
trees that share one ~/.m2/repository). The version gets a leading
"worktree-" prefix so the folders it installs into ~/.m2 are trivial to spot
and clean.

Parameters from the invocation (e.g. `@new-working-tree my_feature`):
1. BRANCH (required) — the branch name, e.g. `my_feature`. If missing, ask
   for it.
2. REF (optional, default `upstream/master`) — the ref the new branch and the
   base version come from, in `<remote>/<branch>` form, e.g. `upstream/0.30.x`.

## Workflow

Run from any checkout of the repository. The version rename always happens
inside the new working tree, never in the invoking checkout.

1. Refresh the source ref and read the base version from it:

       REMOTE=${REF%%/*}
       git fetch "$REMOTE" --quiet
       git show "$REF:pom.xml" | grep -m1 -oP '(?<=<version>)[^<]+' | sed 's/-SNAPSHOT$//'

   This prints the base version, e.g. `0.31`. If the fetch fails, fall back
   to the local ref.
2. Resolve the working tree: a sibling of the main checkout, in a folder
   named "worktree-<branch>" so working trees are easy to spot in the
   parent folder (e.g. ../worktree-my_feature):

       MAIN=$(git worktree list --porcelain | sed -n 's/^worktree //p' | head -1)
       WT=$(dirname "$MAIN")/worktree-$BRANCH

   If "$WT" already exists, reuse it and continue with step 4 (idempotent
   re-runs, e.g. after a rebase).
3. Create the working tree with a new branch from the source ref:

       git worktree add "$WT" -b "$BRANCH" "$REF"

   If the branch already exists, use `git worktree add "$WT" "$BRANCH"` to
   check it out instead. If git refuses because of stale or prunable
   worktree entries, run `git worktree prune` and retry.
4. New version: `worktree-<base>-<branch>-SNAPSHOT`,
   e.g. `worktree-0.31-my_feature-SNAPSHOT`.
5. Inside "$WT" run:

       mvn -B -ntp versions:set -DnewVersion=<new-version> -DgenerateBackupPoms=false

6. Verify inside "$WT" with `git diff --stat` that only `pom.xml` files
   changed (one version line each, about 15 in Hyperfoil). Anything else:
   stop and report.
7. Commit inside "$WT" on its own single-line commit:

       Working tree version <new-version>

Report the working tree path at the end so the user can cd into it.

## Notes

- The version commit must never go upstream: drop it before opening a PR.
- To restore the shared version before a PR, run the step 5 command inside
  the working tree with the plain base version instead (e.g. `0.31-SNAPSHOT`).
- Worktree artifacts in ~/.m2 are easy to clean in one go:

       rm -rf ~/.m2/repository/io/hyperfoil/*/worktree-*
