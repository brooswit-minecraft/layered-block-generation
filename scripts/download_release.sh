#!/usr/bin/env bash
# Downloads one published release's API record, jar and (when it has one) sha512 file into a new folder.
# Usage: download_release.sh VERSION DIR    Needs GH_TOKEN and GITHUB_REPOSITORY.
set -euo pipefail
version=$1
dir=$2
if ! [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$ ]]; then
  echo "::error::version must look like 1.2.3"
  exit 1
fi
mkdir "$dir"
gh api "repos/$GITHUB_REPOSITORY/releases/tags/v$version" > "$dir/release.json"
jar=$(python3 "$(dirname "$0")/distribution.py" jar "$version")
gh release download "v$version" --repo "$GITHUB_REPOSITORY" --dir "$dir" \
  --pattern "$jar" --pattern "$jar.sha512"
