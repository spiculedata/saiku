#!/usr/bin/env bash
# Coverage gate (saiku#2011). Fails if any module's JaCoCo line coverage drops
# below its floor in .coverage-thresholds.json. Run after `mvn verify`, which
# writes target/site/jacoco/jacoco.csv for every module with tests.
#
# Floors are ratchets, not targets: raise one explicitly when coverage goes up.
#
# saiku#2460: an empty, missing, null or malformed threshold map used to leave
# the loop with nothing to check and exit 0 — silently disabling every Java
# line-coverage floor. The map is now parsed and validated up front, and any
# jq failure propagates: the gate fails rather than checks zero modules.
set -euo pipefail

cd "$(dirname "$0")/.."
THRESHOLDS=.coverage-thresholds.json
fail=0

if [[ ! -r "$THRESHOLDS" ]]; then
  echo "::error::$THRESHOLDS is missing or unreadable — the coverage gate has nothing to enforce"
  exit 1
fi

rows=$(jq -r '
  if (.modules | type) != "object" or (.modules | length) == 0 then
    error(".modules must be a nonempty object")
  else .modules | to_entries[]
  | if (.value | type) != "number" or .value <= 0 or .value > 100 then
      error("floor for \(.key) must be a number in (0, 100]")
    else "\(.key)\t\(.value)"
    end
  end' "$THRESHOLDS") || {
  echo "::error::$THRESHOLDS is malformed or declares no usable module floors — refusing to pass the coverage gate (see jq error above)"
  exit 1
}

while IFS=$'\t' read -r module floor; do
  csv="${module}/target/site/jacoco/jacoco.csv"
  if [[ ! -f "$csv" ]]; then
    echo "::error::No JaCoCo report for ${module} (${csv}) — did mvn verify run its tests?"
    fail=1
    continue
  fi
  # Columns: GROUP,PACKAGE,CLASS,INSTRUCTION_MISSED,INSTRUCTION_COVERED,
  #          BRANCH_MISSED,BRANCH_COVERED,LINE_MISSED,LINE_COVERED,...
  read -r missed covered < <(awk -F, 'NR > 1 { missed += $8; covered += $9 }
                                     END { print missed + 0, covered + 0 }' "$csv")
  # Two-decimal formatting is for display only (saiku#2201): the comparison
  # below uses the raw counts, so 49.999% cannot pass a 50% floor by rounding.
  pct=$(awk -v m="$missed" -v c="$covered" 'BEGIN { total = m + c; printf "%.2f", total ? 100 * c / total : 0 }')
  echo "  ${module}: ${pct}% line coverage (floor ${floor}%)"
  if awk -v m="$missed" -v c="$covered" -v f="$floor" \
      'BEGIN { total = m + c; pct = total ? 100 * c / total : 0; exit !(pct < f) }'; then
    echo "::error::${module} line coverage ${pct}% is below floor ${floor}% — add tests or justify lowering the floor"
    fail=1
  fi
done <<<"$rows"

exit "$fail"
