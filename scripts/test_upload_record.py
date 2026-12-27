"""Whole send jobs against a pretend GitHub, CurseForge and Nexus: repeats, lost answers, late arrivals,
overlapping runs and releases sent out of order."""
import hashlib
import io
import itertools
import json
import unittest
from pathlib import Path
from unittest import mock
from urllib.error import HTTPError, URLError

import curseforge_release as cr
import distribution
import test_nexus_release
import upload_record
from test_curseforge_release import Base, FakeCurseForge, ON, Response, make_jar, make_release
from test_nexus_release import FakeNexus, entry

BOT = "github-actions[bot]"


class FakeGitHub:
    """GitHub's deployments and releases, as far as the send jobs use them."""

    def __init__(self, releases=("0.8.0",)):
        self.deployments, self.releases = [], list(releases)

    def __call__(self, request, timeout=None):
        path = request.full_url.split("/repos/o/r", 1)[1]
        body = json.loads(request.data) if request.data else None
        if path.startswith("/releases?"):
            answer = [{"tag_name": f"v{v}", "draft": False, "prerelease": "-" in v} for v in self.releases]
        elif path == "/deployments":
            self.deployments.insert(0, {"id": len(self.deployments) + 1, "creator": {"login": BOT},
                                        "statuses": [], **body})
            answer = self.deployments[0]
        elif body:
            answer = self.find(path)["statuses"]
            answer.append(body)
        else:
            if "/statuses?" in path:
                answer = self.find(path)["statuses"]
            else:
                task, environment = path.split("?task=")[1].split("&")[:2]
                answer = [d for d in self.deployments
                          if (d["task"], f"environment={d['environment']}") == (task, environment)]
            page = int(path.rsplit("page=", 1)[1])
            answer = answer[(page - 1) * 100:page * 100]
        return Response(json.dumps(answer).encode())

    def find(self, path):
        return next(d for d in self.deployments if d["id"] == int(path.split("/")[2]))

    def ends(self):
        return [[status["state"] for status in d["statuses"]] for d in self.deployments]


def run_record(github, output, site, command, **environ):
    output.write_text("")
    environ = {"GH_TOKEN": "g", "GITHUB_REPOSITORY": "o/r", "PLAN": "p", **environ}
    with mock.patch("sys.stdout", io.StringIO()), mock.patch.dict("os.environ", {"GITHUB_OUTPUT": str(output)}):
        upload_record.main([site, command], environ, github)
    return dict(line.split("=", 1) for line in output.read_text().splitlines())


def mixes(first, second, steps):
    """Every order in which the steps of two runs can follow each other."""
    for places in itertools.combinations(range(2 * steps), steps):
        yield [first if n in places else second for n in range(2 * steps)]


class CurseForgeTest(Base):

    def setUp(self):
        super().setUp()
        self.github = FakeGitHub()
        self.write(settings=ON)

    def step(self, command, **environ):
        return run_record(self.github, self.dir / "output", "curseforge", command,
                          **{"VERSION": "0.8.0", "SHA256": hashlib.sha256(self.jar).hexdigest(), **environ})

    def send_job(self, site, dies=False, **environ):
        """start, send, then finish with whatever outcome send wrote."""
        deployment = self.step("start")["deployment"]
        if dies:
            return
        output = self.dir / "send-output"
        output.write_text("")
        with mock.patch("sys.stdout", io.StringIO()), mock.patch.dict("os.environ", {"GITHUB_OUTPUT": str(output)}):
            try:
                cr.main(["send", str(self.dir / "release.json"), str(self.dir)],
                        {"VERSION": "0.8.0", **self.approved(**environ)}, self.dir / "settings", site)
            except SystemExit:
                pass
        written = dict(line.split("=", 1) for line in output.read_text().splitlines())
        self.step("finish", DEPLOYMENT=deployment, OUTCOME=written.get("outcome", ""),
                  FILE_ID=written.get("file_id", ""))

    def test_a_sent_version_is_never_sent_again(self):
        self.send_job(FakeCurseForge())
        self.assertEqual(self.github.ends(), [["success"]])
        self.assertEqual(self.step("check")["state"], "sent")
        again = FakeCurseForge()
        self.assertStops("already sent", self.send_job, again)
        self.assertEqual(again.requests, [])

    def test_a_sent_version_can_t_be_replaced_by_another_jar(self):
        self.send_job(FakeCurseForge())
        self.assertStops("never replaced", self.step, "check", SHA256="0" * 64)

    def test_a_lost_answer_blocks_repeats_until_a_person_looks(self):
        for lost in (TimeoutError(), URLError("lost"), HTTPError("u", 502, "", {}, io.BytesIO(b"")), b"<html>"):
            for found, after in (("not-sent", "clear"), ("sent", "sent")):
                with self.subTest(lost=lost, found=found):
                    self.github = FakeGitHub()
                    self.send_job(FakeCurseForge(lost))
                    self.assertEqual(self.github.ends(), [["error"]])
                    self.assertStops("without a clear answer", self.step, "check")
                    self.assertStops("without a clear answer", self.send_job, FakeCurseForge())
                    self.step("settle", FOUND=found)
                    self.assertEqual(self.step("check")["state"], after)

    def test_a_job_that_dies_while_sending_counts_as_unknown(self):
        self.send_job(FakeCurseForge(), dies=True)
        self.assertEqual(self.github.ends(), [[]])
        self.assertStops("without a clear answer", self.step, "check")

    def test_a_refusal_or_a_stopped_check_can_be_sent_again(self):
        refused = HTTPError("u", 403, "", {}, io.BytesIO(b"no"))
        for site, extra in ((FakeCurseForge(refused), {}), (FakeCurseForge(versions=[]), {}),
                            (FakeCurseForge(), {"CURSEFORGE_TOKEN": ""})):
            self.github = FakeGitHub()
            self.send_job(site, **extra)
            self.assertEqual(self.github.ends(), [["failure"]])
            self.send_job(FakeCurseForge())
            self.assertEqual(self.github.ends(), [["success"], ["failure"]])

    def test_overlapping_runs_send_once(self):
        """Both runs look before either records anything; then each records and looks again, in any order."""
        for order in mixes("A", "B", 2):
            github, going, mine = FakeGitHub(), [], {}
            environ = {"GH_TOKEN": "g", "GITHUB_REPOSITORY": "o/r", "VERSION": "0.8.0"}
            runs = {name: upload_record.Record("curseforge", environ, github) for name in "AB"}
            for name in order:
                if name not in mine:
                    mine[name] = runs[name].create("hash")
                    continue
                try:
                    runs[name].confirm(mine[name], "hash")
                    going.append(name)
                except SystemExit:
                    pass
            with self.subTest(order=order):
                self.assertEqual(len(going), 1)
                self.assertEqual(sorted(github.ends()), [[], ["failure"]])

    def test_a_failed_second_look_sends_nothing_and_leaves_no_unknown_upload(self):
        environ = {"GH_TOKEN": "g", "GITHUB_REPOSITORY": "o/r", "VERSION": "0.8.0"}
        record = upload_record.Record("curseforge", environ, self.github)
        mine = record.create("hash")
        with mock.patch.object(record, "uploads", side_effect=URLError("x")), self.assertRaises(URLError):
            record.confirm(mine, "hash")
        self.assertEqual(self.github.ends(), [["failure"]])

    def test_only_records_made_by_the_workflow_count(self):
        self.send_job(FakeCurseForge())
        self.github.deployments[0]["creator"] = {"login": "someone"}
        self.assertEqual(self.step("check")["state"], "clear")

    def test_records_past_the_first_hundred_still_count(self):
        self.send_job(FakeCurseForge())
        for number in range(150):
            deployment = self.step("start", VERSION=f"1.0.{number}")["deployment"]
            self.step("finish", VERSION=f"1.0.{number}", DEPLOYMENT=deployment, OUTCOME="sent")
        self.assertEqual(self.step("check")["state"], "sent")

    def test_another_version_is_not_affected(self):
        self.send_job(FakeCurseForge(TimeoutError()))
        self.assertEqual(self.step("check", VERSION="0.8.1")["state"], "clear")

    def test_settling_needs_an_unknown_upload_and_a_clear_answer(self):
        self.assertStops("nothing to record", self.step, "settle", FOUND="not-sent")
        self.assertStops("must be", self.step, "settle", FOUND="nothing")

    def test_a_version_uploaded_by_hand_can_be_recorded_so_it_isn_t_sent(self):
        self.step("settle", FOUND="sent")
        self.assertEqual(self.step("check")["state"], "sent")
        self.assertStops("already sent", self.send_job, FakeCurseForge())
        self.assertStops("nothing to record", self.step, "settle", FOUND="sent")

    def test_the_record_waits_for_nothing_and_merges_nothing(self):
        self.step("start")
        [made] = self.github.deployments
        self.assertEqual((made["auto_merge"], made["required_contexts"], made["environment"]),
                         (False, [], "curseforge-record"))
        self.assertEqual(made["payload"], {"version": "0.8.0", "sha256": hashlib.sha256(self.jar).hexdigest(),
                                           "plan": "p"})


class NexusTest(test_nexus_release.Base):
    """The steps of nexus-publish.yml's send job, in its order."""

    def setUp(self):
        super().setUp()
        self.github, self.site = FakeGitHub(), FakeNexus()
        self.sent, self.page = [], None
        git = mock.patch.object(distribution, "code_revision", return_value="a" * 40)
        git.start()
        self.addCleanup(git.stop)

    def release(self, version, **more):
        self.write(jar=make_jar(version), version=version, **more)
        if version not in self.github.releases:
            self.github.releases.append(version)

    def record(self, command, version, **environ):
        sha256 = hashlib.sha256((self.dir / distribution.jar_name(version)).read_bytes()).hexdigest()
        return run_record(self.github, self.dir / "record-output", "nexus", command, VERSION=version, SHA256=sha256,
                          **environ)

    def arrive(self, version, updates="false"):
        """The file becomes visible on Nexus, now or a while after the upload."""
        self.site.versions["77"].append(entry(100 + len(self.site.versions["77"]), version))
        if updates == "true":
            self.page = version

    def steps(self, version="0.8.0", arrives=True, dies=False):
        """The send job, stopping between its steps so that another run can go in between."""
        look = self.record("check", version)
        output = self.dir / "newest-output"
        output.write_text("")
        with mock.patch("sys.stdout", io.StringIO()), mock.patch.dict("os.environ", {"GITHUB_OUTPUT": str(output)}):
            distribution.main(["newest"], {"VERSION": version, "GH_TOKEN": "g", "GITHUB_REPOSITORY": "o/r"},
                              self.github)
        newest = output.read_text().strip().removeprefix("newest=")
        yield
        try:
            prepared = self.run_step("prepare", self.site, VERSION=version, NEWEST=newest, RECORD=look["state"],
                                     UNRESOLVED=look["unresolved"])
        finally:
            listed = [line[7:] for line in (self.dir / "output").read_text().splitlines()
                      if line.startswith("listed=")]
            if listed and listed[0]:
                self.record("resolve", version, LISTED=listed[0])
        yield
        started = None
        if prepared["send"] == "true":
            started = self.record("start", version)["deployment"]
            yield
            self.sent.append(version)
            if arrives:
                self.arrive(version, prepared["update_mod_version"])
            if dies:
                return
            yield
        try:
            self.run_step("finish", self.site, VERSION=version, ACTION_RESULT="success" if arrives else "failure")
        finally:
            if started:
                ended = dict(line.split("=", 1) for line in (self.dir / "output").read_text().splitlines())
                self.record("finish", version, DEPLOYMENT=started, OUTCOME=ended.get("outcome", ""),
                            FILE_ID=ended.get("file_id", ""))

    def job(self, *args, **kwargs):
        """The whole job. True when it is green."""
        try:
            for _ in self.steps(*args, **kwargs):
                pass
            return True
        except SystemExit:
            return False

    def test_a_first_upload_is_recorded_and_never_repeated(self):
        self.assertTrue(self.job())
        self.assertEqual(self.github.ends(), [["success"]])
        self.assertTrue(self.job())
        self.assertEqual((self.sent, self.github.ends()), (["0.8.0"], [["success"]]))

    def test_a_version_that_appears_after_the_last_look_is_not_sent_again(self):
        self.assertFalse(self.job(arrives=False))
        self.assertEqual(self.github.ends(), [["error"]])
        for _ in range(3):  # still not listed: every rerun stops, however often it is tried
            self.assertFalse(self.job())
        self.assertEqual(self.sent, ["0.8.0"])
        self.arrive("0.8.0", "true")
        self.assertTrue(self.job())
        self.assertEqual((self.sent, self.github.ends()), (["0.8.0"], [["error", "success"]]))

    def test_a_job_that_dies_after_the_upload_blocks_repeats_too(self):
        self.job(arrives=False, dies=True)
        self.assertEqual(self.github.ends(), [[]])
        self.assertFalse(self.job())
        self.assertEqual(self.sent, ["0.8.0"])

    def test_an_unclear_upload_blocks_every_newer_version_of_the_page(self):
        self.job(arrives=False)
        self.release("0.9.0")
        self.assertFalse(self.job("0.9.0"))
        self.assertEqual(self.sent, ["0.8.0"])
        self.arrive("0.8.0", "true")  # had 0.9.0 gone first, this would have set the page back
        self.assertTrue(self.job("0.9.0"))
        self.assertEqual((self.sent, self.page), (["0.8.0", "0.9.0"], "0.9.0"))
        self.assertEqual(self.github.ends(), [["success"], ["error", "success"]])

    def test_only_a_person_can_clear_an_upload_that_never_arrives(self):
        self.job(arrives=False)
        with self.assertRaisesRegex(SystemExit, "Nexus is asked directly"):
            self.record("settle", "0.8.0", FOUND="sent")
        self.record("settle", "0.8.0", FOUND="not-sent")
        self.assertTrue(self.job())
        self.assertEqual(self.sent, ["0.8.0", "0.8.0"])

    def test_even_after_that_nexus_is_asked_again_before_sending(self):
        self.job(arrives=False)
        self.record("settle", "0.8.0", FOUND="not-sent")
        self.arrive("0.8.0", "true")
        self.assertTrue(self.job())
        self.assertEqual(self.sent, ["0.8.0"])

    def interleave(self, first, second):
        """Runs two jobs in every order their steps can mix, as if GitHub ran both at once."""
        for order in mixes(0, 1, 5):
            self.github, self.site = FakeGitHub(), FakeNexus()
            self.sent, self.page = [], None
            for version in {first[0], second[0]}:
                self.release(version)
            jobs = [self.steps(version, arrives) for version, arrives in (first, second)]
            green = [True, True]
            for turn in (*order, 0, 1):
                try:
                    next(jobs[turn], None)
                except SystemExit:
                    green[turn] = False
            yield order, green

    def test_two_overlapping_runs_of_one_version_send_it_once(self):
        for arrives in (True, False):
            for order, green in self.interleave(("0.8.0", arrives), ("0.8.0", arrives)):
                with self.subTest(arrives=arrives, order=order):
                    self.assertEqual(self.sent, ["0.8.0"])
                    self.assertEqual(any(green), arrives)

    def test_overlapping_runs_of_two_versions_never_leave_the_older_one_as_the_page_s_version(self):
        for order, green in self.interleave(("0.8.0", True), ("0.9.0", True)):
            with self.subTest(order=order):
                for version in ("0.8.0", "0.9.0"):  # whichever had to stop is simply run again
                    self.assertTrue(self.job(version))
                self.assertEqual((sorted(self.sent), self.page), (["0.8.0", "0.9.0"], "0.9.0"))

    def test_an_older_release_sent_later_keeps_the_page_s_version(self):
        self.release("0.9.0")
        self.assertTrue(self.job("0.9.0"))
        self.assertTrue(self.job("0.8.0"))
        self.assertEqual((self.sent, self.page), (["0.9.0", "0.8.0"], "0.9.0"))

    def test_a_release_that_came_out_while_this_one_waited_counts(self):
        job = self.steps("0.8.0")  # planned while 0.8.0 was the newest
        self.release("0.9.0")
        for _ in job:
            pass
        self.assertEqual((self.sent, self.page), (["0.8.0"], None))


if __name__ == "__main__":
    unittest.main()
