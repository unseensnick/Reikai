#!/usr/bin/env bash
# Fetches the public test pages the page erase, fill and lettering parity tests replay, checks them
# against the pinned checksum, and points RK_ERASE_PARITY at them. Without it those tests skip, so CI
# fails here instead when the download or the checksum does not hold.
#
# Usage: scripts/ci/fetch-test-pages.sh <dir>. In a GitHub Actions job it also exports RK_ERASE_PARITY.
set -euo pipefail

url="https://github.com/unseensnick/reikai-models/releases/download/test-pages-14/test-pages-14.zip"
sha256="9b8d1b39090e1afc334201a893f716d5d56fc60674fa8a7a91a62ccbd696d727"
dir="${1:?dir}"

mkdir -p "$dir"
curl -fsSL --retry 3 -o "$dir/test-pages.zip" "$url"
echo "$sha256  $dir/test-pages.zip" | sha256sum -c -
unzip -q -o "$dir/test-pages.zip" -d "$dir/pages"
rm "$dir/test-pages.zip"
if [ -n "${GITHUB_ENV:-}" ]; then echo "RK_ERASE_PARITY=$dir/pages" >> "$GITHUB_ENV"; fi
echo "Test pages in $dir/pages"
