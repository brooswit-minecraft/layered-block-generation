"""Keeps docs/nexus-listing.md in step with the mod's own metadata. Nothing here contacts Nexus Mods."""
import re
import tomllib
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
METADATA = ROOT / "src/main/templates/META-INF/neoforge.mods.toml"
PLATFORM = {"minecraft", "neoforge"}
PAGE = "https://www.nexusmods.com/minecraft/mods/"


def properties(path):
    lines = (ROOT / path).read_text(encoding="utf-8").splitlines()
    pairs = [line.split("=", 1) for line in lines if "=" in line and not line.lstrip().startswith("#")]
    return {key.strip(): value.strip() for key, value in pairs}


def required_mods():
    """Mod id -> oldest accepted version, for every other mod the jar requires."""
    values = {"mod_version": "0.0.0", **properties("gradle.properties")}
    text = re.sub(r"\$\{(\w+)}", lambda match: values[match[1]], METADATA.read_text(encoding="utf-8"))
    metadata = tomllib.loads(text)
    own = {mod["modId"] for mod in metadata["mods"]}
    return {dependency["modId"]: re.match(r"\[([^,\]]+)", dependency["versionRange"])[1]
            for mod in own for dependency in metadata["dependencies"].get(mod, [])
            if dependency["type"] == "required" and dependency["modId"] not in PLATFORM | own}


class NexusListingTest(unittest.TestCase):
    def setUp(self):
        self.settings = properties("distribution.properties")
        self.listing = (ROOT / "docs/nexus-listing.md").read_text(encoding="utf-8")
        self.rows = {match[1]: (match[2], match[3]) for match in
                     re.finditer(r"^\| [^|]+ \| `(\w+)` \| ([^| ]+) \| ([^|]+) \|$", self.listing, re.M)}
        self.description = re.search(r"```bbcode\n(.*?)```", self.listing, re.S)[1]

    def test_own_page_is_blank_or_a_mod_number(self):
        self.assertRegex(self.settings["nexus_mod_id"], r"^([1-9][0-9]*)?$")

    def test_requirements_are_the_jars_own(self):
        self.assertEqual({mod: version for mod, (version, _) in self.rows.items()}, required_mods())

    def test_layered_blocks_is_its_verified_nexus_page(self):
        page = PAGE + self.settings["nexus_layered_blocks_mod_id"]
        self.assertRegex(page, r"/[1-9][0-9]*$")
        self.assertEqual(self.rows["layeredslopes"][1], f"Nexus requirement: {page}")
        self.assertEqual(set(re.findall(re.escape(PAGE) + r"\d+", self.listing)), {page})

    def test_description_names_each_requirement_with_its_version(self):
        for mod, (version, link) in self.rows.items():
            url = link.split(": ", 1)[1]
            self.assertRegex(self.description, rf"\[url={re.escape(url)}\][^\[]+\[/url\] {re.escape(version)} or newer", mod)

    def test_no_workflow_touches_nexus(self):
        for workflow in (ROOT / ".github/workflows").glob("*.y*ml"):
            self.assertNotIn("nexus", workflow.read_text(encoding="utf-8").lower(), workflow.name)


if __name__ == "__main__":
    unittest.main()
