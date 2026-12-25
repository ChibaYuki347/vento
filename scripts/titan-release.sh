#!/bin/bash
# SPDX-FileCopyrightText: 2026 The Vento Titan contributors
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Publish the APK of a finished "Titan APK" run as a GitHub release, which the
# phone can install from anywhere. It is the file the run built and tested, not
# a new build.
#
#   scripts/titan-release.sh RUN_ID [NOTES]
set -euo pipefail

repo=ChibaYuki347/vento
run=${1:?usage: $0 RUN_ID [NOTES]}
notes=${2:-}

IFS=$'\t' read -r name result branch commit number < <(gh run view "$run" -R "$repo" \
    --json workflowName,conclusion,headBranch,headSha,number \
    --jq '[.workflowName,.conclusion,.headBranch,.headSha,.number]|@tsv' | tr -d '\r')
if [ "$name" != 'Titan APK' ] || [ "$result" != success ] || [ "$branch" != titan ]; then
    echo "run $run is not a successful Titan APK run on titan ($name, $result, $branch)" >&2
    exit 1
fi

# In the checkout's build directory, by a relative path: gh is a Windows
# program there, and a /tmp path from Git Bash means nothing to it.
cd "$(dirname "$0")/.."
out=build/titan-release
mkdir -p "$out"
apk=$out/vento-titan.apk
id=$(gh api "repos/$repo/actions/runs/$run/artifacts" \
    --jq '.artifacts[]|select(.name=="vento-titan.apk").id' | tr -d '\r')
gh api "repos/$repo/actions/artifacts/$id/zip" > "$apk"
# Not wrapped in another zip: the APK itself has its manifest at the top.
unzip -l "$apk" AndroidManifest.xml > /dev/null

gh release create "8-titan.$number" "$apk" -R "$repo" --target "$commit" \
    --title "Vento Titan $number" --notes "${notes:-Built from $commit.}" --latest
