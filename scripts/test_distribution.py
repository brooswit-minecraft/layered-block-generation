"""Which events and releases may be sent, and the shape of the workflows that hold the credentials."""
import io
import json
import re
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import distribution as d
from test_curseforge_release import settings_text

ROOT = Path(__file__).resolve().parents[1]
WORKFLOWS = ROOT / ".github/workflows"
REPO = d.REPOSITORY
JAR = d.jar_name("0.8.0")
MAIN = "refs/heads/main"
SHA = "a" * 40


def release_run(**overrides):
    run = {"event": "push", "head_branch": "main", "conclusion": "success", "head_sha": SHA,
           "head_repository": {"full_name": REPO}, "path": ".github/workflows/release.yml"}
    return {"workflow_run": {**run, **overrides}}


def release(version="0.8.0", commit=SHA, **overrides):
    bot = {"login": "github-actions[bot]"}
    return {"tag_name": f"v{version}", "target_commitish": commit, "draft": False, "prerelease": "-" in version,
            "author": bot, "assets": [{"name": f"{d.MOD_ID}-{version}.jar", "uploader": bot}], **overrides}


class AskedTest(unittest.TestCase):
    def test_finished_release_run_on_main_asks_to_send_its_commit(self):
        self.assertEqual(d.asked("workflow_run", release_run(), MAIN, REPO), {"commit": SHA, "send": True})

    def test_pull_request_fork_branch_failed_and_other_runs_stop(self):
        for wrong in ({"event": "pull_request"}, {"event": "workflow_dispatch"}, {"head_branch": "feature"},
                      {"head_repository": {"full_name": "someone/" + REPO.split("/")[1]}}, {"head_repository": None},
                      {"conclusion": "failure"}, {"conclusion": "cancelled"},
                      {"path": ".github/workflows/ci.yml"}, {"path": None}):
            with self.subTest(wrong=wrong), self.assertRaises(SystemExit):
                d.asked("workflow_run", release_run(**wrong), MAIN, REPO)

    def test_other_events_and_refs_stop(self):
        by_hand = {"inputs": {"version": "0.8.0", "send": True}}
        for name in ("pull_request", "pull_request_target", "push", "release", "schedule", "issue_comment"):
            with self.subTest(name=name), self.assertRaises(SystemExit):
                d.asked(name, {**release_run(), **by_hand}, MAIN, REPO)
        for ref in ("refs/pull/9/merge", "refs/heads/feature", "refs/tags/v0.8.0"):
            for name, event in (("workflow_run", release_run()), ("workflow_dispatch", by_hand)):
                with self.subTest(name=name, ref=ref), self.assertRaises(SystemExit):
                    d.asked(name, event, ref, REPO)

    def test_by_hand_only_checks_unless_send_is_on(self):
        for send, expected in ((False, False), (None, False), ("false", False), (True, True), ("true", True)):
            event = {"inputs": {"version": "0.8.0", "send": send}}
            self.assertEqual(d.asked("workflow_dispatch", event, MAIN, REPO), {"version": "0.8.0", "send": expected})
        for version in ("", "v0.8.0", "0.8", "0.8.0 x", "0.8.0\nsend=true", "../0.8.0"):
            with self.subTest(version=version), self.assertRaises(SystemExit):
                d.asked("workflow_dispatch", {"inputs": {"version": version}}, MAIN, REPO)


class PickTest(unittest.TestCase):
    def pick(self, request, *releases, commit=SHA):
        return d.pick(request, releases, lambda tag: commit)

    def test_the_release_made_by_that_run(self):
        old = release("0.7.0", "b" * 40)
        self.assertEqual(self.pick({"commit": SHA}, old, release()), "0.8.0")
        self.assertIsNone(self.pick({"commit": "c" * 40}, old, release()))
        self.assertIsNone(self.pick({"commit": SHA}, release(draft=True)))

    def test_moved_tag_or_two_releases_stop(self):
        with self.assertRaises(SystemExit):
            self.pick({"commit": SHA}, release(), commit="b" * 40)
        with self.assertRaises(SystemExit):
            self.pick({"commit": SHA}, release(), release("0.8.1"))
        with self.assertRaises(SystemExit):
            self.pick({"version": "0.9.0"}, release())

    def test_a_tag_that_is_no_version_stops(self):
        for tag in ("nightly", "0.8.0", "v0.8", "v0.8.0 x"):
            with self.subTest(tag=tag), self.assertRaisesRegex(SystemExit, "not a release version"):
                self.pick({"commit": SHA}, {**release(), "tag_name": tag})

    def test_a_release_or_jar_put_there_by_hand_stops(self):
        person = {"login": "someone"}
        jar = JAR
        for change in ({"author": person}, {"assets": [{"name": jar, "uploader": person}]}, {"assets": []},
                       {"assets": [{"name": jar}]}):
            for request in ({"commit": SHA}, {"version": "0.8.0"}):
                with self.subTest(change=change, request=request), self.assertRaises(SystemExit):
                    self.pick(request, release(**change))

    def test_newest_is_the_highest_full_release(self):
        releases = [release("0.9.0"), release("0.10.0"), release("0.11.0-alpha.1"), release("0.12.0", draft=True)]
        self.assertTrue(d.is_newest("0.10.0", releases))
        self.assertFalse(d.is_newest("0.9.0", releases))
        self.assertFalse(d.is_newest("0.11.0-alpha.1", releases))


class JarNameTest(unittest.TestCase):
    def test_it_is_printed_for_the_shell_steps(self):
        with mock.patch("sys.stdout", new_callable=io.StringIO) as out:
            d.main(["jar", "0.8.0"])
        self.assertEqual(out.getvalue(), f"{d.MOD_ID}-0.8.0.jar\n")
        with self.assertRaises(SystemExit):
            d.main(["jar", "../0.8.0"])


class TagTest(unittest.TestCase):
    def test_only_a_tag_on_main_passes(self):
        with tempfile.TemporaryDirectory() as folder:
            def git(*args):
                return d.subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid",
                                         "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false", *args],
                                        cwd=folder, check=True, capture_output=True, text=True).stdout.strip()
            git("init", "-q", "-b", "main")
            git("commit", "-q", "--allow-empty", "-m", "one")
            git("tag", "-a", "v0.1.0", "-m", "annotated")
            git("checkout", "-q", "-b", "side")
            git("commit", "-q", "--allow-empty", "-m", "side")
            git("tag", "v0.2.0")
            git("checkout", "-q", "main")
            on_main, real = git("rev-parse", "main"), d.subprocess.run
            with mock.patch.object(d.subprocess, "run", lambda *a, **k: real(*a, cwd=folder, **k)):
                self.assertEqual(d.tag_commit("v0.1.0"), on_main)
                for tag in ("v0.2.0", "v0.3.0"):
                    with self.subTest(tag=tag), self.assertRaises(SystemExit):
                        d.tag_commit(tag)


class FindTest(unittest.TestCase):
    def find(self, event, releases, name="workflow_run"):
        with tempfile.TemporaryDirectory() as folder:
            (Path(folder) / "event").write_text(json.dumps(event))
            environ = {"GITHUB_EVENT_NAME": name, "GITHUB_EVENT_PATH": f"{folder}/event", "GITHUB_REF": MAIN,
                       "GITHUB_REPOSITORY": REPO, "GH_TOKEN": "t"}
            with mock.patch("sys.stdout", io.StringIO()), \
                    mock.patch.dict("os.environ", {"GITHUB_OUTPUT": f"{folder}/output"}):
                d.main(["find"], environ, lambda request, timeout: io.BytesIO(json.dumps(releases).encode()),
                       lambda tag: SHA)
            return dict(line.split("=", 1) for line in (Path(folder) / "output").read_text().splitlines())

    def test_outputs(self):
        self.assertEqual(self.find(release_run(), [release()]), {"version": "0.8.0", "send": "true"})
        self.assertEqual(self.find(release_run(head_sha="b" * 40), [release()]),
                         {"version": "", "send": "false"})

    def test_newest_is_read_from_github_at_that_moment(self):
        for releases, newest in (([release("0.8.0")], "true"), ([release("0.9.0"), release("0.8.0")], "false")):
            with tempfile.TemporaryDirectory() as folder, mock.patch("sys.stdout", io.StringIO()), \
                    mock.patch.dict("os.environ", {"GITHUB_OUTPUT": f"{folder}/output"}):
                d.main(["newest"], {"VERSION": "0.8.0", "GITHUB_REPOSITORY": REPO, "GH_TOKEN": "t"},
                       lambda request, timeout: io.BytesIO(json.dumps(releases).encode()))
                self.assertEqual((Path(folder) / "output").read_text(), f"newest={newest}\n")


class CurrentTest(unittest.TestCase):
    """The look at main just before a credential is used."""
    settings = {"curseforge": settings_text("curseforge", {"project_id": 1234, "project_slug": "x"}),
                "nexus": settings_text("nexus", {"mod_id": 1624, "file_id": 77})}

    def setUp(self):
        self.folders = {}
        for name in ("ours", "main"):
            folder = tempfile.TemporaryDirectory()
            self.addCleanup(folder.cleanup)
            self.folders[name] = Path(folder.name)
            for path in {*d.SHARED_CODE, *d.SITE_CODE["curseforge"], *d.SITE_CODE["nexus"]}:
                (Path(folder.name) / path).parent.mkdir(parents=True, exist_ok=True)
                (Path(folder.name) / path).write_bytes((ROOT / path).read_bytes())
            (Path(folder.name) / "distribution.properties").write_text("".join(self.settings.values()))

    def check(self, site):
        d.current(site, self.folders["main"], self.folders["ours"])

    def change(self, path, old, new):
        file = self.folders["main"] / path
        text = file.read_text()
        self.assertIn(old, text)
        file.write_text(text.replace(old, new, 1))

    def test_an_unchanged_main_passes(self):
        for site in self.settings:
            self.check(site)

    def test_switched_off_or_another_destination_stops_only_that_site(self):
        for site, other, changes in (
                ("nexus", "curseforge", (("nexus_publishing=enabled", "nexus_publishing=disabled"),
                                         ("nexus_publishing=enabled", "nexus_publishing="),
                                         ("nexus_publishing=enabled\n", ""), ("nexus_mod_id=1624", "nexus_mod_id=1"),
                                         ("nexus_file_id=77", "nexus_file_id=78"))),
                ("curseforge", "nexus", (("curseforge_publishing=enabled", "curseforge_publishing=disabled"),
                                         ("project_id=1234", "project_id=1235"), ("slug=x", "slug=y")))):
            for old, new in changes:
                with self.subTest(site=site, new=new):
                    before = (self.folders["main"] / "distribution.properties").read_text()
                    self.change("distribution.properties", old, new)
                    with self.assertRaises(SystemExit):
                        self.check(site)
                    self.check(other)
                    (self.folders["main"] / "distribution.properties").write_text(before)

    def test_another_place_for_a_required_mod_stops_only_that_site(self):
        for site, other in (("nexus", "curseforge"), ("curseforge", "nexus")):
            for line in d.SITE_SETTINGS[site][3:]:
                with self.subTest(line=line):
                    before = (self.folders["main"] / "distribution.properties").read_text()
                    self.change("distribution.properties", f"{line}=", f"{line}=1")
                    self.assertRaisesRegex(SystemExit, "another one now", self.check, site)
                    self.check(other)
                    (self.folders["main"] / "distribution.properties").write_text(before)

    def test_switched_off_stops_even_if_this_run_started_that_way(self):
        text = "".join(self.settings.values()).replace("enabled", "disabled")
        for folder in self.folders.values():
            (folder / "distribution.properties").write_text(text)
        for site in self.settings:
            self.assertRaises(SystemExit, self.check, site)

    def test_any_change_to_the_publishing_code_stops(self):
        for site in self.settings:
            for path in (*d.SHARED_CODE, *d.SITE_CODE[site]):
                with self.subTest(site=site, path=path):
                    file = self.folders["main"] / path
                    before = file.read_bytes()
                    file.write_bytes(before + b"\n")
                    self.assertRaisesRegex(SystemExit, "publishing code", self.check, site)
                    file.unlink()
                    self.assertRaisesRegex(SystemExit, "can't be read", self.check, site)
                    file.write_bytes(before)

    def test_a_main_that_can_t_be_read_stops(self):
        with self.assertRaisesRegex(SystemExit, "can't be read"):
            d.current("nexus", self.folders["main"] / "missing", self.folders["ours"])

    def test_every_script_a_send_job_runs_is_compared(self):
        for site in self.settings:
            text = (ROOT / d.SITE_CODE[site][0]).read_text()
            used = set(re.findall(r"scripts/\w+\.(?:py|sh)", text))
            self.assertTrue(used <= {*d.SHARED_CODE, *d.SITE_CODE[site]}, used)
            for script in used:
                for module in re.findall(r"^(?:from|import) (\w+)", (ROOT / script).read_text(), re.M):
                    if (ROOT / f"scripts/{module}.py").exists():
                        self.assertIn(f"scripts/{module}.py", d.SHARED_CODE)


class WorkflowTest(unittest.TestCase):
    """The rules that keep credentials away from pull requests, other jobs and unreviewed code."""
    senders = {"curseforge-publish.yml": ("curseforge", "CURSEFORGE_TOKEN", 1),
               "nexus-publish.yml": ("nexus", "NEXUSMODS_API_KEY", 3)}

    def jobs(self, name):
        text = (WORKFLOWS / name).read_text().split("\njobs:\n", 1)[1]
        parts = re.split(r"^  ([a-z-]+):\n", text, flags=re.M)
        return dict(zip(parts[1::2], parts[2::2]))

    def test_only_a_finished_release_on_main_or_a_person_starts_them(self):
        for name in self.senders:
            triggers = (WORKFLOWS / name).read_text().split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
            self.assertEqual(re.findall(r"^  (\w+):", triggers, re.M), ["workflow_run", "workflow_dispatch"], name)
            self.assertIn("    workflows: [Release]\n    types: [completed]\n    branches: [main]\n", triggers)
        self.assertTrue((WORKFLOWS / "release.yml").read_text().startswith("name: Release\n"))

    def test_the_credential_is_only_in_the_send_job(self):
        for name, (environment, secret, uses) in self.senders.items():
            jobs = self.jobs(name)
            for job, text in jobs.items():
                with self.subTest(workflow=name, job=job):
                    self.assertEqual(re.findall(r"secrets\.(\w+)", text), [secret] * uses if job == "send" else [])
                    self.assertEqual("environment:" in text, job == "send")
            self.assertIn(f"\n    environment: {environment}\n", jobs["send"])
            self.assertIn("if: needs.plan.outputs.send == 'true' && github.ref == 'refs/heads/main'", jobs["send"])
            self.assertIn("steps.plan.outputs.enabled == 'true'", jobs["plan"].split("    steps:", 1)[0])
            # No job-wide secret: each step that needs it names it.
            self.assertNotIn("secrets.", jobs["send"].split("    steps:", 1)[0])

    def test_no_step_has_both_the_github_token_and_the_credential(self):
        for name in self.senders:
            for step in self.jobs(name)["send"].split("\n      - ")[1:]:
                self.assertFalse("github.token" in step and "secrets." in step, step)

    def test_no_other_workflow_has_the_credentials_or_environments(self):
        for path in WORKFLOWS.glob("*.yml"):
            if path.name not in self.senders:
                text = path.read_text()
                for word in ("CURSEFORGE_TOKEN", "NEXUSMODS_API_KEY", "environment: curseforge", "environment: nexus",
                             "secrets: inherit"):
                    self.assertNotIn(word, text, path.name)

    def test_permissions_are_the_least(self):
        expected = {
            "curseforge-publish.yml": {"plan": {"contents: read", "deployments: read"},
                                       "send": {"contents: read", "deployments: write"},
                                       "settle": {"contents: read", "deployments: write"}},
            "nexus-publish.yml": {"plan": {"contents: read"}, "send": {"contents: read", "deployments: write"},
                                  "settle": {"contents: read", "deployments: write"}}}
        for name, jobs in expected.items():
            self.assertIn("\npermissions: {}\n", (WORKFLOWS / name).read_text())
            found = {job: set(re.findall(r"^      (\w+: \w+)$", text.split("    permissions:\n", 1)[1]
                                         .split("\n    outputs:")[0].split("\n    steps:")[0]
                                         .split("\n    concurrency:")[0].split("\n    #")[0], re.M))
                     for job, text in self.jobs(name).items()}
            self.assertEqual(found, jobs, name)

    def test_every_action_is_pinned_and_every_job_runs_one_commit(self):
        for name in self.senders:
            text = (WORKFLOWS / name).read_text()
            used = re.findall(r"uses: (\S+)", text)
            self.assertTrue(used)
            for action in used:
                self.assertRegex(action, r"^(actions/checkout|Nexus-Mods/upload-action)@[0-9a-f]{40}$")
            checkouts = text.count("uses: actions/checkout@")
            self.assertEqual(text.count("persist-credentials: false"), checkouts)
            # All code is the run's own commit. main as it is now is only looked at, in the send job.
            self.assertEqual(text.count("          ref: ${{ github.workflow_sha }}\n"), checkouts - 1)
            self.assertEqual(text.count("          ref: main\n          path: main-now\n"), 1)
            self.assertEqual(text.count("main-now"), 2)

    def test_main_is_looked_at_before_anything_is_recorded_or_the_credential_is_used(self):
        for name, (site, secret, _) in self.senders.items():
            steps = self.jobs(name)["send"].split("\n      - ")[1:]
            [look] = [n for n, step in enumerate(steps) if f"distribution.py current {site} main-now" in step]
            after = [n for n, step in enumerate(steps) if f"secrets.{secret}" in step or "upload_record.py" in step]
            self.assertLess(look, min(after), name)
            self.assertNotIn("if:", steps[look])
            self.assertNotIn("continue-on-error", steps[look])

    def test_the_whole_plan_is_handed_to_every_step_that_sends(self):
        for name in self.senders:
            text = self.jobs(name)
            self.assertIn("      plan: ${{ steps.plan.outputs.plan }}\n", text["plan"])
            for step in text["send"].split("\n      - ")[1:]:
                if "_release.py" in step:
                    self.assertIn("APPROVED_PLAN: ${{ needs.plan.outputs.plan }}", step)
            self.assertNotIn("newest", text["plan"])

    def test_nexus_sends_one_at_a_time_for_the_whole_page_and_drops_no_waiting_run(self):
        jobs = self.jobs("nexus-publish.yml")
        for job in ("send", "settle"):
            self.assertIn("    concurrency:\n      group: nexus-upload\n      cancel-in-progress: false\n"
                          "      queue: max\n", jobs[job])
        jobs = self.jobs("curseforge-publish.yml")
        for job in ("send", "settle"):
            self.assertRegex(jobs[job], r"group: curseforge-upload-\$\{\{ \S+ \}\}\n"
                                        r"      cancel-in-progress: false\n      queue: max\n")

    def test_nexus_uploads_only_after_the_upload_is_on_record_and_always_records_the_end(self):
        send = self.jobs("nexus-publish.yml")["send"]
        order = ["upload_record.py nexus check", "distribution.py newest", "nexus_release.py prepare",
                 "upload_record.py nexus resolve", "upload_record.py nexus start", "uses: Nexus-Mods/upload-action@",
                 "nexus_release.py finish", "upload_record.py nexus finish"]
        places = [send.index(words) for words in order]
        self.assertEqual(places, sorted(places))
        [upload] = [s for s in send.split("\n      - ") if "uses: Nexus-Mods" in s]
        self.assertIn("if: steps.start.outputs.deployment != ''", upload)
        [end] = [s for s in send.split("\n      - ") if "nexus finish" in s]
        self.assertIn("if: always() && steps.start.outputs.deployment != ''", end)

    def test_a_person_s_text_never_becomes_shell(self):
        for name in self.senders:
            for step in (WORKFLOWS / name).read_text().split("\n      - "):
                if "run:" in step:
                    self.assertNotIn("${{", step.split("run:", 1)[1].split("\n\n")[0], name)

    def test_ci_tries_the_same_action_commit(self):
        [pinned] = re.findall(r"Nexus-Mods/upload-action@([0-9a-f]{40})", (WORKFLOWS / "nexus-publish.yml").read_text())
        ci = (WORKFLOWS / "ci.yml").read_text()
        self.assertIn(f"repository: Nexus-Mods/upload-action\n          ref: {pinned}\n", ci)

    def test_earlier_nexus_versions_are_never_archived(self):
        self.assertIn("archive_existing_version: 'false'", (WORKFLOWS / "nexus-publish.yml").read_text())


class ReleaseNotesTest(unittest.TestCase):
    def test_only_the_parts_for_github_are_left_out(self):
        notes = "category: minor\n\n### Fixed\n- a thing\n\n## Installation\n\nPut these jars in `mods`."
        for text in (notes, notes.replace("\n", "\r\n"), "### Fixed\n- a thing"):
            with self.subTest(text=text):
                self.assertEqual(d.release_notes({"body": text}, "1.2.3"), "### Fixed\n- a thing")
        for text in (None, " \n", "category: minor\n"):
            with self.subTest(text=text), self.assertRaises(SystemExit):
                d.release_notes({"body": text}, "1.2.3")


if __name__ == "__main__":
    unittest.main()
