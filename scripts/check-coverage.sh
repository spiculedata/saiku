#!/usr/bin/env bash
# Coverage gate (saiku#2011). Fails if any module's JaCoCo line coverage drops
# below its floor in .coverage-thresholds.json. Run after `mvn verify`, which
# writes target/site/jacoco/jacoco.csv for every module with tests.
#
# Floors are ratchets, not targets: raise one explicitly when coverage goes up.
set -euo pipefail

cd "$(dirname "$0")/.."
THRESHOLDS=.coverage-thresholds.json
fail=0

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
done < <(jq -r '.modules | to_entries[] | "\(.key)\t\(.value)"' "$THRESHOLDS")

exit "$fail"
