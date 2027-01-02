#!/usr/bin/env bash
# Stage the Spicule GitHub Packages artifacts into ~/.m2 (saiku#2492;
# accepted design on saiku#2459).
#
# Saiku's build needs five GitHub Packages registries that require a PAT even
# for public downloads, but a pull_request job must never run Maven or npm
# lifecycle code over PR content while that credential is readable. This
# script is the credentialed staging half of the remediation:
#
#   - the coordinates to fetch are PARSED from the reactor poms as plain XML
#     by .github/scripts/stage_packages_artifacts.py (no Maven, no plugins,
#     nothing from the tree is executed);
#   - `dependency:get` runs from a neutral temp directory, so Maven never
#     reads a pom from the checkout (a build extension in a PR pom would
#     otherwise execute while the credential is on disk);
#   - the credentialed settings file lives in a temp directory and is
#     removed on exit, so the build steps that follow this script run with
#     no package credential on disk or in the environment and resolve
#     everything else from Maven Central plus the staged ~/.m2.
#
# Requires GH_PACKAGES_USER + GH_PACKAGES_TOKEN in the environment (a
# classic PAT with read:packages; see AGENTS.md). Idempotent: artifacts
# already in ~/.m2 are not re-fetched.
set -euo pipefail

# The tree whose poms are read; default: this checkout. The parser is the one next to this script, so
# a copy taken from the base branch never runs a file of the tree it reads (saiku#2805).
root=${1:-$(git rev-parse --show-toplevel)}
here=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
: "${GH_PACKAGES_USER:?GH_PACKAGES_USER must be set}"
: "${GH_PACKAGES_TOKEN:?GH_PACKAGES_TOKEN must be set}"

coords=$(python3 -I "$here/.github/scripts/stage_packages_artifacts.py" "$root")

stage_dir=$(mktemp -d)
trap 'rm -rf "$stage_dir"' EXIT
settings="$stage_dir/settings.xml"

cat > "$settings" <<EOF
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
  <servers>
    <server><id>github-mondrian-saiku</id><username>${GH_PACKAGES_USER}</username><password>${GH_PACKAGES_TOKEN}</password></server>
    <server><id>github-olap4j</id><username>${GH_PACKAGES_USER}</username><password>${GH_PACKAGES_TOKEN}</password></server>
    <server><id>github-olap4j-xmlaserver</id><username>${GH_PACKAGES_USER}</username><password>${GH_PACKAGES_TOKEN}</password></server>
    <server><id>github-saiku-query</id><username>${GH_PACKAGES_USER}</username><password>${GH_PACKAGES_TOKEN}</password></server>
    <server><id>github-ossie</id><username>${GH_PACKAGES_USER}</username><password>${GH_PACKAGES_TOKEN}</password></server>
  </servers>
</settings>
EOF

# Every registry is offered for every coordinate so transitive dependencies
# (e.g. the FoodMart data jars Mondrian pulls in) resolve regardless of
# which of the five publishes them.
#
# ORDER MATTERS (saiku#2197 merge-queue failure). GitHub Packages serves any
# spiculedata package from any of these URLs, and when several repositories
# return identical snapshot metadata Maven keeps the FIRST one and records
# its id in the artifact's _remote.repositories. The credential-less
# `mvn verify` that follows only trusts a staged file if that recorded id is
# a repository the reactor poms enable for the artifact's kind. The root pom
# declares github-mondrian-saiku, github-olap4j and github-olap4j-xmlaserver
# releases-only, so a SNAPSHOT (saiku-query 0.4-SNAPSHOT) recorded against
# one of them is "cached from a remote repository ID that is unavailable",
# Maven re-fetches it from github-saiku-query without a credential, and the
# build dies on a 401. The snapshot-enabled registries therefore come FIRST.
# A warm actions/setup-java cache hid this; any pom change (a new cache key)
# exposed it on a cold ~/.m2.
remotes='github-saiku-query::default::https://maven.pkg.github.com/spiculedata/saiku-query,github-ossie::default::https://maven.pkg.github.com/spiculedata/ossie,github-mondrian-saiku::default::https://maven.pkg.github.com/spiculedata/mondrian-saiku,github-olap4j::default::https://maven.pkg.github.com/spiculedata/olap4j,github-olap4j-xmlaserver::default::https://maven.pkg.github.com/spiculedata/olap4j-xmlaserver'

mkdir -p ~/.m2
cd "$stage_dir"
while IFS= read -r coordinate; do
  [ -n "$coordinate" ] || continue
  echo "Staging ${coordinate}"
  # Fully-qualified plugin + get goal: resolves the artifact and its
  # transitive dependencies into ~/.m2. It is a dependency-resolution goal,
  # not a lifecycle goal, and no pom from the checkout is read here.
  mvn -B -ntp -q -s "$settings" \
    org.apache.maven.plugins:maven-dependency-plugin:3.7.0:get \
    -Dartifact="$coordinate" -DremoteRepositories="$remotes"
done <<< "$coords"

echo "Staged $(grep -c . <<< "$coords") GitHub Packages artifacts; credential removed."
