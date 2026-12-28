#!/usr/bin/env bash
# Test suite for scripts/quality-report.sh. Each case builds a throwaway Git
# fixture (floor files + surefire/JaCoCo output) and asserts the report's row
# status, notes, verdict and --strict exit code (saiku#2203).
#
#   scripts/quality-report.test.sh
set -uo pipefail

REPORT="$(cd "$(dirname "$0")" && pwd)/quality-report.sh"
pass=0
fail=0

# build_fixture <coverage-floor-or-empty> <test-floor-or-empty> <surefire:yes|no> <jacoco-csv:yes|below|no>
# Prints the fixture root; the caller is responsible for `rm -rf`-ing it.
build_fixture() {
  local cov_floor="$1" test_floor="$2" surefire="$3" jacoco="$4" dir
  dir=$(mktemp -d)
  git -C "$dir" init -q
  mkdir -p "$dir/.github" "$dir/demo/target/surefire-reports" "$dir/demo/target/site/jacoco"

  if [ -n "$test_floor" ]; then
    printf '{\n  "modules": {\n    "demo": %s\n  }\n}\n' "$test_floor" \
      >"$dir/.github/test-floors.json"
  else
    printf '{"modules":{}}\n' >"$dir/.github/test-floors.json"
  fi
  if [ -n "$cov_floor" ]; then
    printf '{\n  "modules": {\n    "demo": %s\n  }\n}\n' "$cov_floor" \
      >"$dir/.coverage-thresholds.json"
  else
    printf '{"modules":{}}\n' >"$dir/.coverage-thresholds.json"
  fi

  if [ "$surefire" = yes ]; then
    printf '<testsuite tests="2" failures="0" errors="0" skipped="0"/>\n' \
      >"$dir/demo/target/surefire-reports/TEST-demo.xml"
  fi
  if [ "$jacoco" != no ]; then
    # 8 of 10 lines covered (80%); "below" trims it to 7 of 10 (70%).
    local covered=8
    [ "$jacoco" = below ] && covered=7
    printf 'GROUP,PACKAGE,CLASS,INSTRUCTION_MISSED,INSTRUCTION_COVERED,BRANCH_MISSED,BRANCH_COVERED,LINE_MISSED,LINE_COVERED\n' \
      >"$dir/demo/target/site/jacoco/jacoco.csv"
    printf 'demo,org demo,Demo,%s,1,0,0,%s,%s\n' "$((10 - covered))" "$((10 - covered))" "$covered" \
      >>"$dir/demo/target/site/jacoco/jacoco.csv"
  fi
  printf '%s' "$dir"
}

# expect <description> <fixture-root> <expected-strict-exit> <grep-pattern-in-output>
expect() {
  local desc="$1" dir="$2" want_exit="$3" pattern="$4" out got
  out=$(cd "$dir" && bash "$REPORT" --strict --title T 2>&1)
  got=$?
  if [ "$got" = "$want_exit" ] && printf '%s' "$out" | grep -q "$pattern"; then
    pass=$((pass + 1))
    printf 'ok   %s\n' "$desc"
  else
    fail=$((fail + 1))
    printf 'FAIL %s (want exit %s matching /%s/, got exit %s)\n---\n%s\n---\n' \
      "$desc" "$want_exit" "$pattern" "$got" "$out"
  fi
  rm -rf "$dir"
}

# --- declared coverage floor, no JaCoCo CSV: unmeasured, not a pass ----------
d=$(build_fixture 80 1 yes no)
expect "missing CSV with present surefire XML is 'not measured', strict fails" \
  "$d" 1 'not measured'
d=$(build_fixture 80 1 yes no)
expect "missing CSV names jacoco.csv in a note" \
  "$d" 1 'jacoco.csv is missing'

# --- present CSV below its floor: a regression, strict fails -----------------
d=$(build_fixture 80 1 yes below)
expect "CSV below its floor flags the row ⚠️ and strict fails (test floor passes)" \
  "$d" 1 '⚠️'

# --- present CSV above its floor: green, strict passes -----------------------
d=$(build_fixture 80 1 yes yes)
expect "CSV above its floor keeps ✅ and strict passes" \
  "$d" 0 'every measured signal is at or above its floor'

# --- no coverage floor declared: a missing CSV is simply a dash, not a defect -
d=$(build_fixture '' 1 yes no)
expect "missing CSV without a declared floor stays ok and strict passes" \
  "$d" 0 'every measured signal is at or above its floor'

printf '\n%s passed, %s failed\n' "$pass" "$fail"
[ "$fail" -eq 0 ]
