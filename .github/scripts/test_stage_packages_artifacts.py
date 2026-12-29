#!/usr/bin/env python3
"""Tests for the GitHub Packages staging coordinate parser (saiku#2492).

Hermetic: plain XML fixtures, no Maven, no network. Run with the rest of the
CI-script suite (the `scripts` job of ci.yml):

    python3 -m unittest discover -s .github/scripts -p 'test_*.py' -v
"""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import stage_packages_artifacts as stage

ROOT = Path(__file__).resolve().parent.parent.parent


class RepoParserTest(unittest.TestCase):
    """The parser against the repository's own poms."""

    def test_the_reactor_yields_the_documented_cross_org_coordinates(self):
        coordinates = stage.cross_org_coordinates(ROOT)
        self.assertEqual(
            coordinates,
            [
                "bi.saiku.ossie:ossie-core:0.1.0",
                "bi.saiku.ossie:ossie-sql:0.1.0",
                "eigenbase:eigenbase-properties:1.1.2",
                "eigenbase:eigenbase-resgen:1.3.1",
                "eigenbase:eigenbase-xom:1.3.1",
                "mondrian-data-foodmart-hsql:mondrian-data-foodmart-hsql:0.1",
                "org.olap4j:olap4j:1.2.0-spicule-1",
                "org.olap4j:olap4j-xmla:1.2.0-spicule-1",
                "org.olap4j:olap4j-xmlaserver:1.3.0-spicule-jakarta",
                "org.saiku:saiku-query:0.4-SNAPSHOT",
                "pentaho:mondrian:4.8.1.34",
            ],
        )



class RemoteOrderTest(unittest.TestCase):
    """saiku#2197 merge-queue failure: the staging script must offer the
    snapshot-enabled registries before the releases-only ones.

    GitHub Packages serves every spiculedata package from every registry URL,
    and on identical snapshot metadata Maven records the FIRST repository in
    _remote.repositories. The credential-less `mvn verify` distrusts a staged
    SNAPSHOT recorded against a repository the root pom declares
    releases-only, re-fetches it without a credential and fails on a 401.
    """

    POM_NS = {"m": "http://maven.apache.org/POM/4.0.0"}

    def _snapshot_policy_by_id(self) -> dict[str, bool]:
        import xml.etree.ElementTree as ET

        project = ET.parse(ROOT / "pom.xml").getroot()
        policies = {}
        for repo in project.findall("m:repositories/m:repository", self.POM_NS):
            repo_id = repo.findtext("m:id", namespaces=self.POM_NS)
            enabled = repo.findtext("m:snapshots/m:enabled", namespaces=self.POM_NS)
            policies[repo_id] = (enabled or "true").strip() == "true"
        return policies

    def _staged_remote_ids(self) -> list[str]:
        import re

        script = (ROOT / "scripts" / "stage-packages-artifacts.sh").read_text()
        match = re.search(r"^remotes='([^']+)'", script, re.MULTILINE)
        self.assertIsNotNone(match, "remotes= line not found in the staging script")
        return [entry.split("::", 1)[0] for entry in match.group(1).split(",")]

    def test_snapshot_enabled_registries_are_offered_first(self):
        policies = self._snapshot_policy_by_id()
        staged = self._staged_remote_ids()
        for repo_id in staged:
            self.assertIn(repo_id, policies, f"{repo_id} is not declared in the root pom")
        flags = [policies[repo_id] for repo_id in staged]
        self.assertTrue(flags[0], f"first staged registry {staged[0]} is releases-only")
        self.assertEqual(
            flags,
            sorted(flags, reverse=True),
            f"a releases-only registry precedes a snapshot-enabled one: {staged}",
        )

class ParserTest(unittest.TestCase):
    """Synthetic poms exercising the resolution rules."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)

    def write_pom(self, relative: str, body: str) -> None:
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(body, encoding="utf-8")

    def pom(self, body: str, name: str = "pom.xml") -> list[str]:
        self.write_pom(name, body)
        return stage.cross_org_coordinates(self.root)

    def test_versioned_cross_org_dependency_is_listed(self):
        self.assertEqual(
            self.pom("""
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <dependencies>
    <dependency>
      <groupId>org.saiku</groupId>
      <artifactId>saiku-query</artifactId>
      <version>1.0</version>
    </dependency>
  </dependencies>
</project>
"""),
            ["org.saiku:saiku-query:1.0"],
        )

    def test_property_version_resolves_from_the_same_pom(self):
        self.assertEqual(
            self.pom("""
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <properties><ossie.version>2.3.4</ossie.version></properties>
  <dependencies>
    <dependency>
      <groupId>bi.saiku.ossie</groupId>
      <artifactId>ossie-core</artifactId>
      <version>${ossie.version}</version>
    </dependency>
  </dependencies>
</project>
"""),
            ["bi.saiku.ossie:ossie-core:2.3.4"],
        )

    def test_versionless_declaration_resolves_from_another_pom(self):
        # The module declares no version; the BOM's dependencyManagement (a
        # different scanned pom) supplies it.
        self.write_pom(
            "saiku-bom/pom.xml",
            """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <properties><saiku-query.version>9.9-SNAPSHOT</saiku-query.version></properties>
  <dependencyManagement>
    <dependencies>
      <dependency>
        <groupId>org.saiku</groupId>
        <artifactId>saiku-query</artifactId>
        <version>${saiku-query.version}</version>
      </dependency>
    </dependencies>
  </dependencyManagement>
</project>
""",
        )
        self.write_pom(
            "saiku-core/saiku-service/pom.xml",
            """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <dependencies>
    <dependency>
      <groupId>org.saiku</groupId>
      <artifactId>saiku-query</artifactId>
    </dependency>
  </dependencies>
</project>
""",
        )
        self.assertEqual(
            stage.cross_org_coordinates(self.root), ["org.saiku:saiku-query:9.9-SNAPSHOT"]
        )

    def test_central_group_ids_are_ignored(self):
        self.assertEqual(
            self.pom("""
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <dependencies>
    <dependency>
      <groupId>com.google.guava</groupId>
      <artifactId>guava</artifactId>
      <version>33.0.0-jre</version>
    </dependency>
  </dependencies>
</project>
"""),
            [],
        )

    def test_unresolvable_cross_org_version_is_a_hard_error(self):
        with self.assertRaises(ValueError):
            self.pom("""
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <dependencies>
    <dependency>
      <groupId>pentaho</groupId>
      <artifactId>mondrian</artifactId>
      <version>${does-not-exist}</version>
    </dependency>
  </dependencies>
</project>
""")

    def test_project_scoped_property_reference_is_unresolvable(self):
        # ${project.version} belongs to the reactor, not a GitHub Packages
        # artifact; an unresolved reference must fail, not print a literal.
        with self.assertRaises(ValueError):
            self.pom("""
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <dependencies>
    <dependency>
      <groupId>pentaho</groupId>
      <artifactId>mondrian</artifactId>
      <version>${project.version}</version>
    </dependency>
  </dependencies>
</project>
""")

    def test_duplicate_declarations_are_deduped(self):
        self.write_pom(
            "saiku-bom/pom.xml",
            """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <dependencyManagement>
    <dependencies>
      <dependency>
        <groupId>org.olap4j</groupId>
        <artifactId>olap4j</artifactId>
        <version>1.2.0-spicule-1</version>
      </dependency>
    </dependencies>
  </dependencyManagement>
</project>
""",
        )
        self.write_pom(
            "module/pom.xml",
            """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <dependencies>
    <dependency>
      <groupId>org.olap4j</groupId>
      <artifactId>olap4j</artifactId>
      <version>1.2.0-spicule-1</version>
    </dependency>
  </dependencies>
</project>
""",
        )
        self.assertEqual(
            stage.cross_org_coordinates(self.root), ["org.olap4j:olap4j:1.2.0-spicule-1"]
        )

    def test_build_output_poms_are_ignored(self):
        self.write_pom(
            "module/target/dependency/pom.xml",
            """
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <dependencies>
    <dependency>
      <groupId>pentaho</groupId>
      <artifactId>mondrian</artifactId>
      <version>9.9.9-stale</version>
    </dependency>
  </dependencies>
</project>
""",
        )
        self.assertEqual(stage.cross_org_coordinates(self.root), [])


if __name__ == "__main__":
    unittest.main()
