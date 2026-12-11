#!/usr/bin/env bash
# Assembles the GitHub Pages site into a staging directory: site/ holds the hand-written HTML, CSS
# and icon, plus one translated index.html per language folder (site/<lang>/). The screenshots are
# taken from design/screenshots/ so they are not duplicated in Git. Used by
# .github/workflows/pages.yml and by `mise pages-preview`.
set -euo pipefail

out="${1:-_site}"
repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

mkdir -p "$out/screenshots"
cp "$repo/site/index.html" "$repo/site/styles.css" "$repo/site/icon.svg" "$out/"
cp "$repo"/design/screenshots/*.png "$out/screenshots/"
for page in "$repo"/site/*/index.html; do
  lang="$(basename "$(dirname "$page")")"
  mkdir -p "$out/$lang"
  cp "$page" "$out/$lang/"
done

echo "Assembled the site in $out"
