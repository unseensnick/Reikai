#!/usr/bin/env bash
# Fetches the public test pages the page erase, fill and lettering parity tests replay, checks them
# against the pinned checksum, and points RK_ERASE_PARITY at them. Without it those tests skip, so CI
# fails here instead when the download or the checksum does not hold.
#
# Usage: scripts/ci/fetch-test-pages.sh <dir>. In a GitHub Actions job it also exports RK_ERASE_PARITY.
set -euo pipefail

url="https://github.com/unseensnick/reikai-models/releases/download/test-pages-2/test-pages-2.zip"
sha256="afc8dfb8f57894c7ee74a946d94efa251af4f84b093234e52cf92e0bf42768ce"
dir="${1:?dir}"

mkdir -p "$dir"
curl -fsSL --retry 3 -o "$dir/test-pages.zip" "$url"
echo "$sha256  $dir/test-pages.zip" | sha256sum -c -
unzip -q -o "$dir/test-pages.zip" -d "$dir/pages"
rm "$dir/test-pages.zip"
if [ -n "${GITHUB_ENV:-}" ]; then echo "RK_ERASE_PARITY=$dir/pages" >> "$GITHUB_ENV"; fi
echo "Test pages in $dir/pages"
