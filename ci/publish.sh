#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
repo=MikhailXiaomaikou/VPS-connection-for-andrioid
[[ "$GITHUB_REPOSITORY" == "$repo" && "$GITHUB_REF" == refs/heads/main ]]
[[ "$GITHUB_SHA" == "$(git rev-parse HEAD)" ]]
read -r code name source < build/updates.txt
[[ "$source" == release && "$code" =~ ^[0-9]+$ && "$name" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
tag=v$name
# Do not promote an obsolete job, including a rerun of an old commit.
if [[ "$(gh api "repos/$repo/commits/main" --jq .sha)" != "$GITHUB_SHA" ]]; then
    echo "main advanced during the build. A newer run will publish."
    exit 0
fi
# gh creates a draft before uploading the assets. Never overwrite a released tag.
gh release create "$tag" -R "$repo" --target "$GITHUB_SHA" --latest \
    --title "云渡 $name" --notes-file build/release-notes.md \
    build/VPSLink-arm64-v8a.apk build/VPSLink-x86_64.apk build/updates.txt build/SOURCES.md
# Read the actual uploaded artifacts back before asking phones to use them.
remote=$(mktemp -d "${RUNNER_TEMP:-/tmp}/vpslink-download.XXXXXXXX")
gh release download "$tag" -R "$repo" --dir "$remote"
cmp build/updates.txt "$remote/updates.txt"
java -cp build/tests dev.vpslink.UpdateFeedTest "$remote/updates.txt" "$remote"
cp build/updates.txt updates.txt
git config user.name 'github-actions[bot]'
git config user.email '41898282+github-actions[bot]@users.noreply.github.com'
git add -- updates.txt
git commit -m "Publish Android $tag update feed [skip ci]" --only -- updates.txt
# A normal fast-forward push fails safely if someone else just changed main.
git -c credential.helper= -c 'credential.https://github.com.helper=!gh auth git-credential' \
    push "https://github.com/$repo.git" HEAD:refs/heads/main
