#!/usr/bin/env python3
"""Runs the whole Nexus send job against a pretend Nexus on this machine.

  offline_nexus_upload.py ACTION_DIR

ACTION_DIR is a checkout of Nexus-Mods/upload-action at the commit nexus-publish.yml pins. The real
prepare step, that action's real code (with the inputs nexus-publish.yml gives it), the real finish step
and the real upload record around them run in order, for first uploads, repeats, lost answers, late arrivals,
refusals, overlapping runs and releases sent out of order. Nothing leaves this machine: every address is
127.0.0.1, GitHub is pretended in memory and the key is made up.
"""
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import zipfile
from contextlib import redirect_stdout
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import distribution
import nexus_release as nr
from test_curseforge_release import make_jar, make_release, settings_text
from test_upload_record import FakeGitHub, run_record

KEY = "made-up-key-for-the-offline-test"
WORKFLOW = Path(__file__).resolve().parents[1] / ".github/workflows/nexus-publish.yml"
FILE = "77"
SETTINGS = settings_text("nexus", {"mod_id": 1624, "file_id": FILE})
# Required mod id -> its made-up page number and file ID, as the settings above give them.
PLACES = nr.read_settings(SETTINGS)["places"]


class PretendNexus:
    """Enough of the v3 API to upload to, keeping what it was sent."""

    def __init__(self):
        self.uploads, self.versions, self.changelogs, self.calls, self.requirements = {}, [], [], [], {}
        self.offers_required_mods = True
        # "METHOD path" -> "refuse" (does nothing), "lose answer" (does it, then breaks), or "show late" (does
        # it and breaks, but the version isn't listed until `appear`)
        self.trouble, self.late = {}, []
        nexus = self

        class Handler(BaseHTTPRequestHandler):
            def do(self):
                body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                self.reply(*nexus.answer(self.command, self.path, dict(self.headers), body))

            do_GET = do_POST = do_PUT = do

            def reply(self, status, value, headers=()):
                if status is None:  # the connection breaks
                    self.close_connection = True
                    return
                data = json.dumps(value).encode()
                self.send_response(status)
                for name, text in (*headers, ("Content-Length", str(len(data)))):
                    self.send_header(name, text)
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.address = f"http://127.0.0.1:{self.server.server_port}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def answer(self, method, path, headers, body):
        name = f"{method} {path.split('?')[0]}"
        self.calls.append(name)
        storage = path.startswith("/storage/")
        has_key = any(k.lower() == "apikey" for k in headers)
        if storage == has_key or not storage and {k.lower(): v for k, v in headers.items()}["apikey"] != KEY:
            return 401, {"detail": "the key goes to the API, and only there"}
        trouble = self.trouble.get(name)
        if trouble == "refuse":
            return 503, {"detail": "try later"}
        result = self.act(method, path.split("?")[0], body)
        if trouble == "show late":
            self.late.append(self.versions.pop())
        return (None, None) if trouble else result

    def appear(self):
        self.versions += self.late
        self.late = []
        return len(self.versions)

    def page_version(self):
        """What the mod page would show: the last version that was sent to become it."""
        return next((v["version"] for v in reversed(self.versions) if v["sent"]["update_mod_version"]), None)

    def act(self, method, path, body):
        parts = path.strip("/").split("/")
        if parts[0] == "storage":
            upload = self.uploads[parts[1]]
            if method == "PUT":
                upload["parts"][int(parts[2])] = body
                return 200, {}, [("ETag", f'"{hashlib.md5(body).hexdigest()}"')]
            upload["data"] = b"".join(upload["parts"][n] for n in sorted(upload["parts"]))
            return 200, {}
        if (method, path) == ("POST", "/uploads/multipart"):
            asked, number = json.loads(body), str(len(self.uploads) + 1)
            size, part = int(asked["size_bytes"]), 300
            count = -(-size // part)
            self.uploads[number] = {"parts": {}, "size": size, "filename": asked["filename"]}
            at = f"{self.address}/storage/{number}"
            return 201, {"data": {"id": number, "part_size_bytes": part, "complete_presigned_url": f"{at}/complete",
                                  "part_presigned_urls": [f"{at}/{n + 1}" for n in range(count)]}}
        if parts[0] == "uploads":
            upload = self.uploads[parts[1]]
            ready = len(upload.get("data", b"")) == upload["size"]
            return (200, {"data": {"id": parts[1], "state": "available"}}) if ready else (409, {})
        if path == f"/mod-files/{FILE}/versions":
            if method == "POST":
                self.versions.append({"id": str(500 + len(self.versions)), "security_scan_status": "pending",
                                      "sent": json.loads(body), "version": json.loads(body)["version"],
                                      "category": json.loads(body)["file_category"]})
                return 201, {"data": {"version": self.versions[-1]}}
            return 200, {"data": {"versions": self.versions}}
        if path == "/games/minecraft/mods/1624":
            return 200, {"data": {"id": "900"}}
        if path == "/mods/900/files":
            return 200, {"data": {"mod_files": [{"id": FILE}]}}
        if path == "/mods/900/changelogs":
            if method == "POST":
                self.changelogs.append(json.loads(body))
                return 201, {"data": {}}
            return 200, {"data": self.changelogs, "meta": {"total_count": len(self.changelogs)}}
        for page, file in PLACES.values():
            if path == f"/games/minecraft/mods/{page}":
                return 200, {"data": {"id": f"9{page}"}}
            if path == f"/mods/9{page}/files":
                return 200, {"data": {"mod_files": [{"id": file}]}}
            if path == f"/mod-files/{file}/versions":
                offered = [{"id": f"8{file}", "version": "0.3.0", "category": "main"}]
                return 200, {"data": {"versions": offered if self.offers_required_mods else []}}
        if path.startswith("/mod-file-versions/") and path.endswith("/dependencies/ranges"):
            if method == "PUT":
                self.requirements[parts[1]] = json.loads(body)["dependency_definitions"]
            return 200, {"data": {"dependency_definitions": self.requirements.get(parts[1], [])}}
        return 404, {}


def action_settings():
    """The `with:` lines nexus-publish.yml gives the action."""
    block = WORKFLOW.read_text().split("uses: Nexus-Mods/upload-action@", 1)[1].split("        with:\n", 1)[1]
    return dict(re.findall(r"^          (\w+): (.+)$", block.split("\n\n", 1)[0], re.M))


class SendJob:
    def __init__(self, action, folder):
        self.action, self.folder, self.log = Path(action), Path(folder), ""
        self.nexus, self.github, self.jars = PretendNexus(), FakeGitHub(()), {}
        self.release("0.8.0")
        (self.folder / "settings").write_text(SETTINGS)

    def release(self, version):
        self.jars[version] = make_jar(version)
        (self.folder / distribution.jar_name(version)).write_bytes(self.jars[version])
        (self.folder / f"release-{version}.json").write_text(json.dumps(make_release(self.jars[version], version)))
        self.github.releases.append(version)

    def script(self, command, version, **environ):
        output, printed = self.folder / "output", io.StringIO()
        output.write_text("")
        environ = {"VERSION": version, "NEXUSMODS_API_KEY": KEY, "NEXUSMODS_API_BASE": self.nexus.address,
                   "GH_TOKEN": "none", "GITHUB_REPOSITORY": "o/r", **environ}
        os.environ["GITHUB_OUTPUT"] = str(output)
        try:
            with redirect_stdout(printed):
                if command == "newest":
                    distribution.main([command], environ, self.github)
                else:
                    nr.main([command, str(self.folder / f"release-{version}.json"), str(self.folder)], environ,
                            self.folder / "settings", wait=lambda seconds: None)
        finally:
            self.log += printed.getvalue()
        return self.written()

    def written(self):
        return dict(line.split("=", 1) for line in (self.folder / "output").read_text().splitlines())

    def record(self, command, version, **environ):
        return run_record(self.github, self.folder / "record-output", "nexus", command, VERSION=version,
                          SHA256=hashlib.sha256(self.jars[version]).hexdigest(), **environ)

    def upload(self, prepared):
        environ = {"PATH": os.environ["PATH"], "NEXUSMODS_API_BASE": self.nexus.address,
                   "GITHUB_OUTPUT": str(self.folder / "action-output")}
        (self.folder / "action-output").write_text("")
        for name, value in action_settings().items():
            step = re.fullmatch(r"\$\{\{ steps\.prepare\.outputs\.(\w+) \}\}", value)
            if value == "${{ secrets.NEXUSMODS_API_KEY }}":
                value = KEY
            elif step:
                value = prepared[step[1]]
            elif "${{" in value:
                raise SystemExit(f"unexpected action input {name}: {value}")
            environ[f"INPUT_{name.upper()}"] = value.strip("'")
        done = subprocess.run(["node", str(self.action / "dist/index.js")], env=environ, capture_output=True,
                              text=True, timeout=120)
        self.log += done.stdout + done.stderr
        return "success" if done.returncode == 0 else "failure"

    def run(self, trouble=None, version="0.8.0", meanwhile=None):
        """The plan and send jobs' steps in order: what became of the upload step, and whether the run is green.
        `meanwhile` is what happens after this run looked, just before it records its own upload."""
        self.nexus.trouble = trouble or {}
        result = ""
        try:
            plan = self.script("plan", version, NEXUSMODS_API_KEY="")["plan"]
            look = self.record("check", version)
            newest = self.script("newest", version, NEXUSMODS_API_KEY="")["newest"]
            try:
                prepared = self.script("prepare", version, APPROVED_PLAN=plan, NEWEST=newest, RECORD=look["state"],
                                       UNRESOLVED=look["unresolved"])
            finally:
                if self.written().get("listed"):
                    self.record("resolve", version, LISTED=self.written()["listed"])
            result, started = "skipped", None
            if meanwhile:
                meanwhile()
            if prepared["send"] == "true":
                result = "stopped"
                started = self.record("start", version, PLAN=plan)["deployment"]
                result = self.upload(prepared)
            try:
                self.script("finish", version, APPROVED_PLAN=plan, ACTION_RESULT=result)
            finally:
                if started:
                    self.record("finish", version, DEPLOYMENT=started, OUTCOME=self.written().get("outcome", ""),
                                FILE_ID=self.written().get("file_id", ""))
            return result, True
        except SystemExit as stopped:
            self.log += str(stopped)
            return result, False


def check(what, true):
    print(("ok    " if true else "WRONG ") + what)
    if not true:
        raise SystemExit(f"::error::{what}")


def main(action):
    os.environ["no_proxy"] = os.environ["NO_PROXY"] = "127.0.0.1"
    os.environ.pop("GITHUB_STEP_SUMMARY", None)
    if not (Path(action) / "dist/index.js").is_file():
        raise SystemExit(f"{action} has no dist/index.js")
    create, changelog = f"POST /mod-files/{FILE}/versions", "POST /mods/900/changelogs"

    def job(name):
        folder = tempfile.TemporaryDirectory()
        folders.append(folder)
        print(f"\n{name}")
        jobs.append(SendJob(action, folder.name))
        return jobs[-1]

    folders, jobs = [], []

    first = job("First upload")
    first.nexus.versions.append({"id": "400", "version": "0.7.0", "category": "main", "security_scan_status": "clean"})
    earlier = dict(first.nexus.versions[0])
    check("the job is green", first.run() == ("success", True))
    sent = first.nexus.versions[-1]["sent"]
    check("one version was added and the earlier one is unchanged",
          len(first.nexus.versions) == 2 and first.nexus.versions[0] == earlier)
    check("nothing is archived or replaced", sent["archive_existing_file"] is False)
    check("it is a main file that sets the page's version",
          (sent["version"], sent["file_category"], sent["update_mod_version"]) == ("0.8.0", "main", True))
    [stored] = first.nexus.uploads.values()
    with zipfile.ZipFile(io.BytesIO(stored["data"])) as archive:
        check("the zip Nexus got holds only the release's exact jar",
              archive.namelist() == [distribution.jar_name("0.8.0")]
              and archive.read(archive.namelist()[0]) == first.jars["0.8.0"])
    check("it was sent in several parts", len(stored["parts"]) > 1)
    check("the release's changelog was added once", [c["version"] for c in first.nexus.changelogs] == ["0.8.0"])
    check(f"the new file requires {', '.join(PLACES) or 'no other mod'}", first.nexus.requirements.get("501", []) == [
        {"ranges": [{"min_version_id": f"8{file}", "max_version_id": None}]} for _, file in PLACES.values()])
    calls = len(first.nexus.calls)
    check("running it again sends nothing", first.run() == ("skipped", True)
          and not [c for c in first.nexus.calls[calls:] if not c.startswith("GET")])

    lost = job("Nexus adds the version, but its answer is lost")
    check("the job finds the file and is green", lost.run({create: "lose answer"}) == ("failure", True))
    check("running it again sends nothing", lost.run() == ("skipped", True) and len(lost.nexus.versions) == 1)

    late = job("Nexus adds the version, but lists it only after the job has given up")
    check("the job is red", late.run({create: "show late"}) == ("failure", False) and late.nexus.versions == [])
    late.release("0.9.0")
    check("until it is listed, neither it nor a newer version is sent",
          [late.run(), late.run(), late.run(version="0.9.0")] == [("", False)] * 3 and len(late.nexus.uploads) == 1)
    check("once it is listed, a run records it and sends nothing",
          late.nexus.appear() == 1 and late.run() == ("skipped", True) and len(late.nexus.uploads) == 1)
    check("the newer version then goes, and becomes the page's version",
          late.run(version="0.9.0") == ("success", True) and late.nexus.page_version() == "0.9.0")

    for name, call in (("Nexus refuses the new version", create),
                       ("The upload is refused before any file is sent", "POST /uploads/multipart")):
        refused = job(name)
        check("the job is red and nothing is listed",
              refused.run({call: "refuse"})[1] is False and refused.nexus.versions == [])
        check("running it again stops, because the action doesn't say why it failed", refused.run() == ("", False))
        refused.record("settle", "0.8.0", FOUND="not-sent")
        check("after a person recorded that it never arrived, it is sent once",
              refused.run() == ("success", True) and len(refused.nexus.versions) == 1)

    twice = job("Two runs overlap, and both saw that the version was missing")
    others = []
    check("the second run stops before uploading",
          twice.run(meanwhile=lambda: others.append(twice.run())) == ("stopped", False))
    check("the version was sent once", others == [("success", True)] and len(twice.nexus.uploads) == 1)

    order = job("A newer release was sent before an older one")
    order.release("0.9.0")
    check("both are sent, and the page's version stays the newer one",
          [order.run(version=v) for v in ("0.9.0", "0.8.0")] == [("success", True)] * 2
          and len(order.nexus.versions) == 2 and order.nexus.page_version() == "0.9.0")

    if PLACES:
        early = job("A required mod isn't on Nexus yet")
        early.nexus.offers_required_mods = False
        check("the job is red and nothing is uploaded", early.run() == ("", False) and early.nexus.uploads == {})
        early.nexus.offers_required_mods = True
        check("once it is there, the version is sent", early.run() == ("success", True))

    blind = job("Nexus can't say which versions exist")
    check("the job is red and the action never runs",
          blind.run({f"GET /mod-files/{FILE}/versions": "refuse"})[1] is False and blind.nexus.uploads == {})

    notes = job("The file arrives, but the changelog is refused")
    check("the job is red", notes.run({changelog: "refuse"})[1] is False and len(notes.nexus.versions) == 1)
    check("a retry adds only the changelog", notes.run() == ("skipped", True)
          and len(notes.nexus.versions) == 1 and len(notes.nexus.changelogs) == 1)

    print()
    # The action writes its request headers as debug lines. GitHub drops those, and masks a secret in any
    # line; prepare also refuses to go on while debug logging is on.
    shown = [line for job in jobs for line in job.log.splitlines() if not line.startswith("::debug::")]
    check("the key is in no line GitHub shows", shown and not any(KEY in line for line in shown))
    debug = job("Debug logging is on")
    try:
        plan = debug.script("plan", "0.8.0", NEXUSMODS_API_KEY="")["plan"]
        debug.script("prepare", "0.8.0", APPROVED_PLAN=plan, RECORD="clear", UNRESOLVED="", RUNNER_DEBUG="1")
        stopped = False
    except SystemExit:
        stopped = True
    check("the job stops before the key is used", stopped and debug.nexus.calls == [])


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    main(sys.argv[1])
