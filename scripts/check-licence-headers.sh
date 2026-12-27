#!/usr/bin/env bash
# Fails if any tracked Java source file is missing a licence header.
#
# Deliberately checks for the PRESENCE of a copyright/licence notice rather
# than for one exact string. The tree carries several legitimate headers that
# must not be homogenised:
#   - "Copyright <year> Spicule Ltd"            (the default for new files)
#   - "Copyright <year> OSBI Ltd"               (original Saiku copyright holder)
#   - "Copyright 2026 Paul Stoellberger / Spicule"
#   - the Pentaho Eclipse Public License header on the Mondrian override
#     (saiku-webapp/.../mondrian/rolap/SqlStatement.java - see NOTICE)
#
# The notice is only looked for in the LEADING COMMENT BLOCK (the `/* ... */`
# block, or a run of `//` lines, at the top of the file). Licence-shaped words
# in code — an identifier, a field name, a string literal — say nothing about
# the file's header, and accepting them let a headerless file pass (saiku#2397).
#
# This is why Spotless's <licenseHeader> is NOT used: it REPLACES whatever sits
# above the `package` line, which would strip the OSBI and Pentaho notices.
#
# Usage: ./scripts/check-licence-headers.sh [--fix]
set -euo pipefail

ROOT="$(git rev-parse --show-toplevel)"
cd "$ROOT"

HEADER='/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */'

FIX=0
[ "${1:-}" = "--fix" ] && FIX=1

missing=()

# Print the leading comment block of a Java file: skip blank lines, then the
# first `/* ... */` block, or the run of `//` lines, at the top of the file.
# Everything after the first code token is ignored.
leading_comment() {
  awk '
    BEGIN { block = 0; line = 0 }
    !block && !line {
      t = $0
      sub(/^[ \t\r]+/, "", t)
      if (t == "") next                       # blank line before the comment starts
      if (substr(t, 1, 2) == "/*") { block = 1; print; if (index(t, "*/") >= 2) exit; next }
      if (substr(t, 1, 2) == "//") { line = 1; print; next }
      exit                                     # first code token: no leading comment
    }
    block { print; if (index($0, "*/") > 0) exit; next }
    line { t = $0; sub(/^[ \t\r]+/, "", t); if (substr(t, 1, 2) == "//") { print; next } else exit }
  ' "$1"
}

while IFS= read -r f; do
  [ -f "$f" ] || continue
  if ! leading_comment "$f" | grep -qiE 'licen[cs]e|copyright|SPDX'; then
    missing+=("$f")
  fi
done < <(git ls-files '*.java')

if [ ${#missing[@]} -eq 0 ]; then
  echo "licence headers: OK ($(git ls-files '*.java' | wc -l | tr -d ' ') Java files)"
  exit 0
fi

if [ "$FIX" -eq 1 ]; then
  for f in "${missing[@]}"; do
    printf '%s\n%s\n' "$HEADER" "$(cat "$f")" > "$f.tmp" && mv "$f.tmp" "$f"
    echo "stamped $f"
  done
  echo "stamped ${#missing[@]} file(s)"
  exit 0
fi

echo "ERROR: ${#missing[@]} Java file(s) have no licence header:" >&2
printf '  %s\n' "${missing[@]}" >&2
echo >&2
echo "Run ./scripts/check-licence-headers.sh --fix to stamp them." >&2
exit 1
