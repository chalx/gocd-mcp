#!/usr/bin/env bash
# Install or refresh this repository's GoCD skills in Pi's global skills directory.
#
# The repository copy under skills/ is the source of truth. After editing a
# SKILL.md here, run this script again so the globally loaded copy matches it.
#
# Override the destination with PI_SKILLS_DIR if your setup stores global
# skills somewhere else (for example ~/.agents/skills).
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
target="${PI_SKILLS_DIR:-$HOME/.pi/agent/pi-hermes-memory/skills}"
source_root="$repo/skills"

if ! ls "$source_root"/*/SKILL.md >/dev/null 2>&1; then
  echo "No skills found under $source_root" >&2
  exit 1
fi

mkdir -p "$target"
for skill_file in "$source_root"/*/SKILL.md; do
  slug="$(basename "$(dirname "$skill_file")")"
  mkdir -p "$target/$slug"
  cp "$skill_file" "$target/$slug/SKILL.md"
  echo "installed $slug -> $target/$slug/SKILL.md"
done
