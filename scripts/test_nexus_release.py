import contextlib
import hashlib
import io
import json
import re
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock
from urllib.error import HTTPError, URLError

import distribution
import nexus_release as nr
from test_curseforge_release import JAR, Response, make_jar, make_release, settings_text

ON = settings_text("nexus", {"mod_id": 1624, "file_id": 77})
OFF = settings_text("nexus", {"mod_id": 1624, "file_id": ""}, False).replace("enabled", "disabled")
# Required mod id -> its made-up page number and file ID.
PLACES = nr.read_settings(ON)["places"]


def entry(number, version, category="main", scan="clean"):
    return {"id": str(number), "version": version, "category": category, "security_scan_status": scan}


class FakeNexus:
    """The reads and small writes around the upload. offline_nexus_upload.py covers the upload itself."""

    def __init__(self, versions=(), files=("77",), changelogs=(), requirements=()):
        self.versions, self.files = {"77": list(versions)}, list(files)
        self.changelogs, self.requirements, self.requests, self.fail = list(changelogs), list(requirements), [], {}
        # Each required mod has its own page, whose API number is the page number with a 9 in front.
        self.pages = {f"9{page}": [file] for page, file in PLACES.values()}
        for _, file in PLACES.values():
            self.versions[file] = [entry(1, "0.2.9"), entry(3, "0.10.0"), entry(2, "0.3.1", "old_version"),
                                   entry(4, "0.3.0", "removed"), entry(6, "0.3.0-alpha.1")]

    def __call__(self, request, timeout=None):
        path = request.full_url.removeprefix(nr.API)
        self.requests.append((request.get_method(), path, json.loads(request.data) if request.data else None))
        if path in self.fail:
            raise self.fail[path]
        if path == "/games/minecraft/mods/1624":
            data = {"id": "900"}
        elif path == "/mods/900/files":
            data = {"mod_files": [{"id": f} for f in self.files]}
        elif path.startswith("/games/minecraft/mods/") and f"9{path.split('/')[-1]}" in self.pages:
            data = {"id": f"9{path.split('/')[-1]}"}
        elif path.endswith("/files") and path.split("/")[2] in self.pages:
            data = {"mod_files": [{"id": f} for f in self.pages[path.split("/")[2]]]}
        elif path.startswith("/mod-files/"):
            data = {"versions": self.versions[path.split("/")[2]]}
        elif path.endswith("/dependencies/ranges"):
            data = {"dependency_definitions": self.requirements}
        elif path.startswith("/mods/900/changelogs"):
            data = [{"version": v} for v in self.changelogs]
        else:
            raise AssertionError(path)
        return Response(json.dumps({"data": data, "meta": {"total_count": len(self.changelogs)}}).encode())

    @property
    def writes(self):
        return [r for r in self.requests if r[0] != "GET"]


class Base(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.dir = Path(folder.name)
        self.jar = make_jar()
        self.write()

    def write(self, settings=ON, jar=None, version="0.8.0", **release):
        self.jar = jar or self.jar
        (self.dir / distribution.jar_name(version)).write_bytes(self.jar)
        (self.dir / f"release-{version}.json").write_text(json.dumps(make_release(self.jar, version, **release)))
        (self.dir / "settings").write_text(settings)

    def run_step(self, command, site=None, **environ):
        """One step of the workflow. Unless told otherwise, the plan job saw exactly what is on disk now."""
        environ = {"VERSION": "0.8.0", "NEWEST": "true", "NEXUSMODS_API_KEY": "the-key", "RECORD": "clear",
                   "UNRESOLVED": "", **environ}
        if command != "plan" and "APPROVED_PLAN" not in environ:
            environ["APPROVED_PLAN"] = self.run_step("plan", VERSION=environ["VERSION"])["plan"]
        (self.dir / "output").write_text("")
        self.printed = io.StringIO()
        with contextlib.redirect_stdout(self.printed), \
                mock.patch.dict("os.environ", {"GITHUB_OUTPUT": str(self.dir / "output")}):
            nr.main([command, str(self.dir / f"release-{environ['VERSION']}.json"), str(self.dir)], environ,
                    self.dir / "settings", site or self.no_contact, lambda seconds: None)
        return dict(line.split("=", 1) for line in (self.dir / "output").read_text().splitlines())

    def no_contact(self, request, timeout=None):
        raise AssertionError("contacted Nexus")

    def assertStops(self, text, *args, **kwargs):
        with self.assertRaises(SystemExit) as stopped:
            self.run_step(*args, **kwargs)
        self.assertIn(text, str(stopped.exception))
        self.assertNotIn("the-key", str(stopped.exception) + self.printed.getvalue())


class SettingsTest(unittest.TestCase):
    def test_shipped_settings_keep_sending_off(self):
        settings = nr.read_settings(nr.SETTINGS_FILE.read_text())
        self.assertFalse(settings["enabled"])

    def test_enabled_needs_the_place_of_every_required_mod_on_nexus(self):
        self.assertEqual(set(PLACES), set(distribution.OTHER_MODS) - distribution.OFF_NEXUS)
        for lines in distribution.NEXUS_LINES.values():
            for line in lines:
                with self.subTest(line=line), self.assertRaisesRegex(SystemExit, f"enabled without {line}"):
                    nr.read_settings(re.sub(f"(?m)^{line}=.*$", f"{line}=", ON))

    def test_unclear_or_incomplete_settings_stop(self):
        for text in (OFF.replace("disabled", "yes"), OFF.replace("disabled", ""), OFF.replace("disabled", "enabled"),
                     ON.replace("77", "abc"), "nexus_mod_id=1\nnexus_file_id=2\n", ON + "nexus_publishing=enabled\n"):
            with self.subTest(text=text), self.assertRaises(SystemExit):
                nr.read_settings(text)


class ZipTest(unittest.TestCase):
    def test_zip_holds_only_the_same_bytes_every_time(self):
        jar = make_jar()
        data = nr.make_zip(jar, JAR)
        self.assertEqual(data, nr.make_zip(jar, JAR))
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            self.assertEqual(archive.namelist(), [JAR])
            self.assertEqual(archive.read(JAR), jar)


class PlanTest(Base):
    def test_plan_needs_no_key_and_contacts_nobody(self):
        self.write(OFF)
        output = self.run_step("plan", NEXUSMODS_API_KEY="")
        self.assertRegex(output.pop("plan"), "^[0-9a-f]{64}$")
        self.assertEqual(output, {"sha256": hashlib.sha256(self.jar).hexdigest(), "enabled": "false"})
        self.assertIn("disabled in distribution.properties", self.printed.getvalue())

    def test_a_changed_draft_or_mislabelled_release_stops(self):
        for change in ({"draft": True}, {"tag_name": "v0.8.1"}, {"assets": []}):
            self.write(**change)
            with self.subTest(change=change), self.assertRaises(SystemExit):
                self.run_step("plan")
        self.write(jar=make_jar("0.9.0-alpha.1"), version="0.9.0-alpha.1")
        with self.assertRaises(SystemExit):
            self.run_step("plan", VERSION="0.9.0-alpha.1")
        self.write(jar=make_jar())
        (self.dir / JAR).write_bytes(self.jar + b"x")
        with self.assertRaises(SystemExit):
            self.run_step("plan")


class PrepareTest(Base):
    def test_disabled_stops_before_contact(self):
        self.write(OFF.replace("nexus_file_id=", "nexus_file_id=77"))
        for step in ("prepare", "finish"):
            self.assertStops("disabled", step)

    def test_missing_key_other_plan_and_debug_logging_stop_before_contact(self):
        self.assertStops("no NEXUSMODS_API_KEY", "prepare", NEXUSMODS_API_KEY="")
        for plan in ("0" * 64, "", None):
            self.assertStops("isn't what the plan job checked", "prepare", APPROVED_PLAN=plan)
        self.assertStops("debug logging", "prepare", RUNNER_DEBUG="1")

    def test_anything_that_changed_since_the_plan_stops_before_contact(self):
        approved = self.run_step("plan")["plan"]
        jar = self.jar
        for change in ({"settings": ON.replace("77", "78")}, {"settings": ON.replace("1624", "1625")},
                       {"body": "other notes"}, {"prerelease": True}, {"jar": make_jar(extra="# another build\n")}):
            self.write(**{"jar": jar, **change})
            for step in ("prepare", "finish"):
                with self.subTest(change=change, step=step):
                    self.assertStops("isn't what the plan job checked", step, APPROVED_PLAN=approved)
        self.write(jar=jar)
        with mock.patch.object(distribution, "code_revision", return_value="b" * 40):
            self.assertStops("isn't what the plan job checked", "prepare", APPROVED_PLAN=approved)
        self.assertEqual(self.run_step("prepare", FakeNexus(), APPROVED_PLAN=approved)["send"], "true")

    def test_the_key_goes_only_to_nexus(self):
        for base in ("https://example.com/v3", "http://api.nexusmods.com/v3", "http://127.0.0.1.example.com/",
                     "https://api.nexusmods.com/v3/"):
            with self.subTest(base=base):
                self.assertStops("not Nexus's official address", "prepare", NEXUSMODS_API_BASE=base)

    def test_new_version_is_prepared_for_the_action(self):
        site = FakeNexus([entry(1, "0.7.0")])
        output = self.run_step("prepare", site)
        self.assertEqual({k: output[k] for k in ("send", "version", "file_id", "category", "update_mod_version")},
                         {"send": "true", "version": "0.8.0", "file_id": "77", "category": "main",
                          "update_mod_version": "true"})
        self.assertIn(hashlib.sha256(self.jar).hexdigest(), output["description"])
        self.assertLessEqual(len(output["description"]), 255)
        self.assertEqual(Path(output["filename"]).read_bytes(), nr.make_zip(self.jar, JAR))
        self.assertEqual(site.writes, [])

    def test_a_version_on_nexus_is_never_sent_again_whatever_its_category(self):
        for category in ("main", "optional", "old_version", "archived", "removed"):
            for name in ("0.8.0", "v0.8.0"):
                with self.subTest(category=category, name=name):
                    site = FakeNexus([entry(1, name, category)])
                    self.assertEqual(self.run_step("prepare", site)["send"], "false")

    def test_a_version_listed_twice_or_a_file_of_another_mod_stops(self):
        self.assertStops("2 times", "prepare", FakeNexus([entry(1, "0.8.0"), entry(2, "0.8.0")]))
        self.assertStops("not a file of mod 1624", "prepare", FakeNexus(files=["78"]))

    def test_no_answer_from_nexus_never_counts_as_not_there(self):
        for problem in (TimeoutError(), URLError("x"), HTTPError("u", 500, "", {}, io.BytesIO(b"the-reason")),
                        HTTPError("u", 401, "", {}, io.BytesIO(b"no"))):
            site = FakeNexus()
            site.fail["/mod-files/77/versions"] = problem
            with self.subTest(problem=problem):
                self.assertStops("Nexus", "prepare", site)
                self.assertNotIn("send=true", (self.dir / "output").read_text())

    def test_prereleases_and_older_versions_keep_the_page_version(self):
        for newest in ("false", ""):
            self.assertEqual(self.run_step("prepare", FakeNexus(), NEWEST=newest)["update_mod_version"], "false")
        # Nexus has a newer full version, whatever GitHub's list said.
        for name, updates in (("0.9.0", "false"), ("v0.10.0", "false"), ("0.9.0-alpha.1", "true"), ("0.7.9", "true")):
            with self.subTest(name=name):
                output = self.run_step("prepare", FakeNexus([entry(1, name)]))
                self.assertEqual((output["send"], output["update_mod_version"]), ("true", updates))
        self.write(jar=make_jar("0.9.0-alpha.1"), version="0.9.0-alpha.1", prerelease=True)
        output = self.run_step("prepare", FakeNexus(), VERSION="0.9.0-alpha.1")
        self.assertEqual((output["category"], output["update_mod_version"]), ("optional", "false"))


    def test_unclear_earlier_uploads_must_be_on_nexus_before_anything_is_sent(self):
        site = FakeNexus([entry(1, "0.7.0")])
        self.assertStops("may still appear", "prepare", site, RECORD="unknown", UNRESOLVED="0.7.0 0.7.1")
        self.assertIn("listed=0.7.0\n", (self.dir / "output").read_text())
        self.assertNotIn("send=", (self.dir / "output").read_text())
        self.assertStops("may still appear", "prepare", site, RECORD="unknown", UNRESOLVED="0.8.0")
        output = self.run_step("prepare", site, RECORD="unknown", UNRESOLVED="0.7.0")
        self.assertEqual((output["listed"], output["send"]), ("0.7.0", "true"))

    def test_a_sent_version_nexus_no_longer_lists_and_a_missing_record_stop(self):
        self.assertStops("A person has to look", "prepare", FakeNexus(), RECORD="sent")
        self.assertStops("upload record says", "prepare", FakeNexus(), RECORD="")


class FinishTest(Base):
    def test_what_nexus_lists_decides_not_what_the_action_said(self):
        for result in ("success", "failure", "skipped", "cancelled"):
            with self.subTest(result=result):
                site = FakeNexus([entry(5, "0.8.0")])
                output = self.run_step("finish", site, ACTION_RESULT=result)
                self.assertEqual(output, {"outcome": "sent", "file_id": "5"})
                self.assertEqual([w[1] for w in site.writes if "/dependencies/" not in w[1]], ["/mods/900/changelogs"])
                self.assertStops("may still appear", "finish", FakeNexus(), ACTION_RESULT=result)
                self.assertEqual((self.dir / "output").read_text(), "outcome=unknown\n")

    def test_a_listed_file_counts_as_sent_even_if_the_rest_fails(self):
        site = FakeNexus([entry(5, "0.8.0")])
        site.fail["/mods/900/changelogs?page=1&page_size=50"] = TimeoutError()
        self.assertStops("no usable answer", "finish", site)
        self.assertTrue((self.dir / "output").read_text().endswith("outcome=sent\nfile_id=5\n"))

    def test_changelog_is_added_once(self):
        site = FakeNexus([entry(5, "0.8.0")], changelogs=["0.8.0"], requirements=[{"ranges": []}])
        self.run_step("finish", site, ACTION_RESULT="skipped")
        self.assertEqual(site.writes, [])

    def test_quarantined_file_fails_the_run(self):
        self.assertStops("quarantined", "finish", FakeNexus([entry(5, "0.8.0", scan="quarantined")]))


class RequiredFilesTest(unittest.TestCase):
    """The rules for required mods, with made-up ones. RequirementsTest uses this mod's own."""

    def test_a_required_mod_must_have_a_place_unless_it_is_not_on_nexus(self):
        needed = [{"modId": "other", "type": "required", "versionRange": "[0.3.0,)"}]
        self.assertEqual(nr.required_files(needed, {"other": ("8", "88")}), [("other", "8", "88", "0.3.0")])
        self.assertEqual(nr.required_files(needed, {}, {"other"}), [])
        with self.assertRaisesRegex(SystemExit, "requires other"):
            nr.required_files(needed, {})
        self.assertEqual(nr.required_files([{**needed[0], "type": "optional"}], {}), [])

    def test_only_a_plain_minimum_can_be_expressed(self):
        for versions in ("[0.3.0]", "[0.3.0,0.4.0)", "(0.3.0,)", "", None):
            with self.subTest(versions=versions), self.assertRaisesRegex(SystemExit, "plain minimum"):
                nr.required_files([{"modId": "other", "type": "required", "versionRange": versions}],
                                  {"other": ("8", "88")})


class RequirementsTest(Base):
    def setUp(self):
        super().setUp()
        # A mod that requires nothing on Nexus shows that no requirement is ever written for it.
        self.wanted = [{"ranges": [{"min_version_id": "2", "max_version_id": None}]} for _ in PLACES]

    def test_required_range_starts_at_the_lowest_version_that_fits(self):
        site = FakeNexus([entry(5, "0.8.0")], changelogs=["0.8.0"])
        self.run_step("finish", site)
        self.assertEqual(site.writes, [("PUT", "/mod-file-versions/5/dependencies/ranges",
                                        {"dependency_definitions": self.wanted})] if PLACES else [])

    def test_requirements_already_there_are_left_alone(self):
        site = FakeNexus([entry(5, "0.8.0")], changelogs=["0.8.0"], requirements=[{"ranges": []}])
        self.run_step("finish", site)
        self.assertEqual(site.writes, [])

    def test_nothing_is_sent_while_a_required_mod_is_missing_on_nexus(self):
        for other, (page, file) in PLACES.items():
            site = FakeNexus()
            site.versions[file] = [entry(1, "0.2.9"), entry(4, "0.3.0", "removed")]
            self.assertStops(f"no {other} 0.3.0 or newer yet", "prepare", site)
            site = FakeNexus()
            site.pages[f"9{page}"] = ["5"]
            self.assertStops(f"not a file of {other}'s page {page}", "prepare", site)
            self.assertNotIn("send=", (self.dir / "output").read_text())

    def test_a_requirement_that_vanished_after_the_upload_fails_the_run(self):
        for other, (_, file) in PLACES.items():
            site = FakeNexus([entry(5, "0.8.0")])
            site.versions[file] = []
            self.assertStops(f"no {other} 0.3.0 or newer to require", "finish", site)
            self.assertIn("outcome=sent\n", (self.dir / "output").read_text())


if __name__ == "__main__":
    unittest.main()
