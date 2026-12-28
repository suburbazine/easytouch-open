#!/usr/bin/env bash
set -euo pipefail

# Extract the markdown body for a specific release tag (e.g. v0.1.0 or 0.1.0)
# from CHANGELOG.md. Fails non-zero if the section is missing or empty.

if [ $# -lt 1 ]; then
  echo "Usage: $0 <vX.Y.Z>" >&2
  exit 1
fi

TAG="$1"
VER="${TAG#v}"
FILE="${2:-CHANGELOG.md}"

if [ ! -f "$FILE" ]; then
  echo "Changelog file not found: $FILE" >&2
  exit 1
fi

SECTION=$(awk -v ver="$VER" '
  BEGIN { in_sec = 0 }
  /^## \[/ {
    if (in_sec) { exit }
    if (index($0, "## [" ver "]") == 1) { in_sec = 1; next }
  }
  in_sec { print }
' "$FILE" | sed -e 's/[[:space:]]*$//' | awk 'NF { found = 1 } found { print }')

if [ -z "$SECTION" ]; then
  echo "No changelog section found for version $VER in $FILE" >&2
  exit 1
fi

printf '%s\n' "$SECTION"
