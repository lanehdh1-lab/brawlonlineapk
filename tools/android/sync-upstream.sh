#!/bin/sh
# Brings this repo up to the newest Brawl Online code (github.com/sarahkittyy/brawlonline.net):
# everything upstream changed since the commit in tools/android/UPSTREAM, applied here with a
# three-way merge so the Android changes stay. .github is left out (this repo's CI is its own).
# Afterwards: fix any conflicts, commit, and run the android workflow (it stamps the desktop's
# current version by itself).
set -eu
cd "$(git rev-parse --show-toplevel)"
base=$(cat tools/android/UPSTREAM)
git remote get-url up >/dev/null 2>&1 || git remote add up https://github.com/sarahkittyy/brawlonline.net
GIT_LFS_SKIP_SMUDGE=1 git fetch --depth=1000 up main
git cat-file -e "$base^{commit}" || { echo "base $base not fetched; fetch deeper"; exit 1; }
new=$(git rev-parse up/main)
[ "$new" = "$base" ] && { echo "Already at $new"; exit 0; }
git diff --binary "$base" "$new" -- . ':!.github' | git apply --3way --index
echo "$new" > tools/android/UPSTREAM
git add tools/android/UPSTREAM
echo "Applied upstream $base..$new; review and commit."
