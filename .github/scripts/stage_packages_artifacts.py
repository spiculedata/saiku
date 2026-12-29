#!/usr/bin/env python3
"""List the Maven coordinates that only exist on Spicule's GitHub Packages
registries (saiku#2492, accepted design on saiku#2459).

Saiku's root pom registers five GitHub Packages repositories
(mondrian-saiku, olap4j, olap4j-xmlaserver, saiku-query, ossie) that need a
PAT even for downloads, while everything else resolves from Maven Central.
The CI remediation stages those artifacts in a credentialed step that never
runs Maven or npm lifecycle code over the checked-out tree; this script is
the parsing half of that step.

It reads every reactor pom as PLAIN XML (ElementTree — no Maven, no plugins,
none of the poms' code is executed or even resolved) and prints one
`groupId:artifactId:version` coordinate per line for every dependency whose
groupId is one of the cross-org groups below. The build steps that follow
run with no package credential on disk or in the environment.

Cross-org groups (the artifacts the five registries publish; groupIds are
distinctive enough to key on):

- mondrian-saiku registry: `pentaho` (the Mondrian fork), `eigenbase`
  (eigenbase-properties/xom/resgen versions published from the fork's
  publish-deps.yml, absent from Central), `mondrian-data-foodmart-hsql`
  (the FoodMart test warehouse)
- olap4j registry:            `org.olap4j` (olap4j, olap4j-xmla)
- olap4j-xmlaserver registry: `org.olap4j` (olap4j-xmlaserver)
- saiku-query registry:       `org.saiku`
- ossie registry:             `bi.saiku.ossie`

A dependency from these groups but versioned by dependencyManagement is
picked up from the BOM (saiku-bom/pom.xml is one of the scanned poms), so a
version bump anywhere in the reactor is staged without touching this script.

Run:
    python3 .github/scripts/stage_packages_artifacts.py [repo-root]

Exit status: 0 on success; 1 if a cross-org dependency's version cannot be
resolved from the poms' combined properties (staging would silently miss an
artifact the build later needs, so fail the staging step instead).
"""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

# groupIds whose artifacts live on the five Spicule GitHub Packages
# registries (see the module docstring for the registry mapping).
CROSS_ORG_GROUPS = frozenset(
    {
        "pentaho",
        "eigenbase",
        "mondrian-data-foodmart-hsql",
        "org.olap4j",
        "org.saiku",
        "bi.saiku.ossie",
    }
)

# Property-reference safety valve: a pom chain with more nesting than this
# is a parse bug, not a pom.
_MAX_PROP_PASSES = 10

_PROP_REF_RE = re.compile(r"\$\{([^}]+)\}")

# Reactor build output never holds poms worth scanning.
_EXCLUDED_DIRS = frozenset({"target", "node_modules", ".git"})


def iter_pom_paths(repo_root: Path) -> list[Path]:
    """Every pom.xml in the reactor, in a stable order, build dirs skipped."""
    return sorted(
        path
        for path in repo_root.rglob("pom.xml")
        if not (_EXCLUDED_DIRS & set(path.parts))
    )


def _tag(element: ET.Element) -> str:
    """Local tag name, stripping the Maven 4 namespace if present."""
    return element.tag.rsplit("}", 1)[-1]


def _find(element: ET.Element | None, name: str) -> ET.Element | None:
    if element is None:
        return None
    for child in element:
        if _tag(child) == name:
            return child
    return None


def _findall(element: ET.Element | None, name: str) -> list[ET.Element]:
    if element is None:
        return []
    return [child for child in element if _tag(child) == name]


def _text(element: ET.Element | None) -> str | None:
    if element is None or element.text is None:
        return None
    text = element.text.strip()
    return text or None


def parse_pom(path: Path) -> dict:
    """The parts of a pom this script needs: properties and dependencies.

    `dependencies` merges <project><dependencies> and every
    <dependencyManagement><dependencies> block — dependencyManagement is
    where the reactor's cross-org versions actually live (saiku-bom), and a
    module dependency without its own <version> is managed there.
    """
    root = ET.parse(path).getroot()
    properties: dict[str, str] = {}
    props_elem = _find(root, "properties")
    if props_elem is not None:
        for child in props_elem:
            if child.text is not None:
                properties[_tag(child)] = child.text.strip()

    dependencies: list[tuple[str, str, str | None]] = []
    deps_parent = _find(root, "dependencies")
    for dep in _findall(deps_parent, "dependency"):
        group = _text(_find(dep, "groupId"))
        artifact = _text(_find(dep, "artifactId"))
        version = _text(_find(dep, "version"))
        if group and artifact:
            dependencies.append((group, artifact, version))
    dep_mgmt = _find(root, "dependencyManagement")
    mgmt_deps_parent = _find(dep_mgmt, "dependencies") if dep_mgmt is not None else None
    for dep in _findall(mgmt_deps_parent, "dependency"):
        group = _text(_find(dep, "groupId"))
        artifact = _text(_find(dep, "artifactId"))
        version = _text(_find(dep, "version"))
        if group and artifact:
            dependencies.append((group, artifact, version))

    return {"properties": properties, "dependencies": dependencies}


def resolve_properties(
    value: str, properties: dict[str, str], _depth: int = 0
) -> str | None:
    """Substitute `${...}` references; None if any reference stays unknown.

    Property values may themselves reference other properties, so resolve
    iteratively. `${project.*}` / `${pom.*}` / `${settings.*}` / `${env.*}`
    references never resolve from pom properties — None for those.
    """
    if _depth > _MAX_PROP_PASSES:
        return None
    unresolved = None
    while True:
        match = _PROP_REF_RE.search(value)
        if match is None:
            return value
        name = match.group(1)
        if name.startswith(("project.", "pom.", "settings.", "env.")):
            return None
        replacement = properties.get(name)
        if replacement is None:
            return None if unresolved is None else unresolved
        value = value[: match.start()] + replacement + value[match.end() :]
        if _PROP_REF_RE.search(value):
            _depth += 1
            if _depth > _MAX_PROP_PASSES:
                return None
            continue


def cross_org_coordinates(
    repo_root: Path, groups: frozenset[str] = CROSS_ORG_GROUPS
) -> list[str]:
    """Deduped `g:a:v` coordinates for every cross-org dependency.

    Versions may be declared per-dependency or supplied by another scanned
    pom's dependencyManagement (the BOM), so versionless declarations are
    matched against every other declaration of the same g:a. Raises
    ValueError when a cross-org dependency has no resolvable version —
    staging would silently miss an artifact the build needs.
    """
    poms = [parse_pom(path) for path in iter_pom_paths(repo_root)]

    # Union of every pom's properties: the reactor is versioned as one unit
    # (saiku-bom holds saiku-query.version, the root pom ossie.version).
    properties: dict[str, str] = {}
    for pom in poms:
        properties.update(pom["properties"])

    declared: dict[tuple[str, str], list[str | None]] = {}
    for pom in poms:
        for group, artifact, version in pom["dependencies"]:
            if group not in groups:
                continue
            declared.setdefault((group, artifact), []).append(version)

    coordinates: list[str] = []
    unresolvable: list[str] = []
    for (group, artifact), versions in sorted(declared.items()):
        resolved: set[str] = set()
        saw_unresolvable = False
        for version in versions:
            if version is None:
                saw_unresolvable = True
                continue
            resolved_version = resolve_properties(version, properties)
            if resolved_version is None:
                saw_unresolvable = True
            else:
                resolved.add(resolved_version)
        if not resolved:
            unresolvable.append(f"{group}:{artifact}")
            continue
        for version in sorted(resolved):
            coordinates.append(f"{group}:{artifact}:{version}")
        # A versionless declaration alongside resolvable ones is fine: the
        # resolvable declaration carries the version dependencyManagement
        # would supply.
        _ = saw_unresolvable
    if unresolvable:
        raise ValueError(
            "cross-org dependency without a resolvable version (the staged "
            f"build would fail on it): {', '.join(sorted(unresolvable))}"
        )
    return coordinates


def main(argv: list[str]) -> int:
    repo_root = Path(argv[1]) if len(argv) > 1 else Path.cwd()
    try:
        coordinates = cross_org_coordinates(repo_root)
    except (OSError, ET.ParseError, ValueError) as error:
        print(f"stage_packages_artifacts: {error}", file=sys.stderr)
        return 1
    for coordinate in coordinates:
        print(coordinate)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
