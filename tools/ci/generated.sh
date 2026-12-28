#!/bin/bash
# Runs every generator in tools/gen and fails when a file changes: then somebody edited a generated file by hand, or
# changed a source without running its generator. Not tools/dev/grants.py: it edits manifests that people write, and
# `blood check` finds a grant that is missing.
#   tools/ci/generated.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
before=$(git status --porcelain)
[ -z "$before" ] || { echo "there are uncommitted changes, so this would prove nothing" >&2; echo "$before" >&2; exit 1; }
for g in tools/gen/*.py; do
  [ -e "$g" ] || continue
  echo "== $g"; python3 "$g"
done
if [ -n "$(git status --porcelain)" ]; then
  git status --short; git --no-pager diff --stat
  echo "FAILED: a generator writes something else than what is committed" >&2; exit 1
fi
echo "every generated file is up to date"
