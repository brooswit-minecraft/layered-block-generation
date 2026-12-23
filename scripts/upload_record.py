#!/usr/bin/env python3
"""Remembers what was sent to CurseForge and Nexus, so that nothing is sent twice.

CurseForge's upload API can't list a project's files. Nexus can list them, but an upload that seemed to
fail may still appear there later, and its API has no way to make a repeated upload harmless. So each
upload is also a GitHub deployment of the release's tag, visible on the repository's Deployments page. It
is created just before the upload and gets a status afterwards:

  success   the site has the file. The version is never sent again.
  failure   nothing was kept and nothing can still arrive. It may be sent again.
  error, or no status at all   unknown: the site may have the file, or still get it. Nothing is sent
                               again until that is settled.

An unknown end blocks that version. On Nexus it blocks every version, because a late file could otherwise
set the page's version back after a newer one was sent.

  upload_record.py SITE check     writes the outputs state (clear, sent or unknown) and unresolved (the
                                  versions with an unknown end). For CurseForge it stops when unknown.
  upload_record.py nexus resolve  records the versions in LISTED, which Nexus lists by now, as sent
  upload_record.py SITE start     stops unless this version may be sent, then records it as started
  upload_record.py SITE finish    records OUTCOME (sent, not-sent, anything else is unknown)
  upload_record.py SITE settle    records what a person found: FOUND is `not-sent`, or for CurseForge also
                                  `sent`, which records a file uploaded on CurseForge's own site too

SITE is curseforge or nexus. Environment: GH_TOKEN, GITHUB_REPOSITORY, VERSION; SHA256 for check and start,
and for CurseForge's settle; PLAN for start; DEPLOYMENT, OUTCOME and FILE_ID for finish; FOUND for settle.
Never sees a site's credential.
"""
import json
import os
import sys
from urllib.request import Request

from distribution import PUBLISHER, USER_AGENT, VERSION_RE, default_fetch, fail, write_env_file

SITES = {"curseforge": "CurseForge", "nexus": "Nexus"}
DONE = {"success", "failure"}


class Record:
    def __init__(self, site, environ, fetch=default_fetch):
        self.site, self.name, self.version = site, SITES[site], environ["VERSION"]
        if not VERSION_RE.fullmatch(self.version):
            fail(f"version must look like 0.8.0, got {self.version!r}")
        # The environment has its own name, so the one that holds the secret shows only real sends.
        self.task, self.environment = f"{site}-upload", f"{site}-record"
        api = environ.get("GITHUB_API_URL", "https://api.github.com")
        self.url = f"{api}/repos/{environ['GITHUB_REPOSITORY']}/deployments"
        self.run = f"{environ.get('GITHUB_SERVER_URL', 'https://github.com')}/{environ['GITHUB_REPOSITORY']}" \
                   f"/actions/runs/{environ.get('GITHUB_RUN_ID', '')}"
        self.token, self.fetch = environ["GH_TOKEN"], fetch

    def call(self, path="", body=None):
        request = Request(self.url + path, method="POST" if body else "GET",
                          data=json.dumps(body).encode() if body else None,
                          headers={"Authorization": f"Bearer {self.token}", "User-Agent": USER_AGENT,
                                   "Accept": "application/vnd.github+json"})
        with self.fetch(request, timeout=30) as response:
            return json.load(response)

    def pages(self, path):
        for page in range(1, 100):
            batch = self.call(f"{path}per_page=100&page={page}")
            yield from batch
            if len(batch) < 100:
                return

    def uploads(self):
        """Every recorded upload to this site, each with all the states it ever had."""
        return [{"id": d["id"], "version": (d.get("payload") or {}).get("version"),
                 "sha256": (d.get("payload") or {}).get("sha256"),
                 "states": {s["state"] for s in self.pages(f"/{d['id']}/statuses?")}}
                for d in self.pages(f"?task={self.task}&environment={self.environment}&")
                if (d.get("creator") or {}).get("login") == PUBLISHER]

    def unknown(self, uploads):
        """The uploads without a known end that stand in this version's way."""
        return [u for u in uploads if not u["states"] & DONE
                and (self.site == "nexus" or u["version"] == self.version)]

    def state(self, sha256, uploads):
        """clear, sent or unknown. Stops when this version was sent with another jar."""
        for upload in uploads:
            if upload["version"] == self.version and "success" in upload["states"]:
                if upload["sha256"] != sha256:
                    fail(f"v{self.version} is already on {self.name} with another jar ({upload['sha256']}). "
                         "A sent version is never replaced; make a new release.")
                return "sent"
        return "unknown" if self.unknown(uploads) else "clear"

    def stop_unless_clear(self, state, uploads):
        if state == "sent":
            fail(f"v{self.version} was already sent to {self.name}. Nothing was sent now.")
        if state == "unknown":
            versions = ", ".join(sorted({f"v{u['version']}" for u in self.unknown(uploads)}))
            fail(f"an earlier upload of {versions} ended without a clear answer, so {self.name} may already "
                 "have it or still get it. Nothing was sent now. See \"When something goes wrong\" in docs/publishing-setup.md.")

    def create(self, sha256, plan=""):
        # required_contexts and auto_merge: this only records something, it must not wait for or merge anything.
        made = self.call(body={"ref": f"v{self.version}", "task": self.task, "environment": self.environment,
                               "payload": {"version": self.version, "sha256": sha256, "plan": plan},
                               "auto_merge": False, "required_contexts": [],
                               "description": f"{self.name} upload of {self.version}"})
        return made["id"]

    def confirm(self, mine, sha256):
        """Looks again once the upload is on record. Of two runs that overlap, only the first goes on."""
        try:
            earlier = [u for u in self.uploads() if u["id"] < mine]
            self.stop_unless_clear(self.state(sha256, earlier), earlier)
        except (SystemExit, Exception):
            self.status(mine, "failure", "Stopped before anything was sent")
            raise

    def status(self, deployment, state, description):
        self.call(f"/{int(deployment)}/statuses", {"state": state, "description": description[:140],
                                                   "log_url": self.run, "auto_inactive": False})

    def start(self, sha256, plan):
        uploads = self.uploads()
        self.stop_unless_clear(self.state(sha256, uploads), uploads)
        mine = self.create(sha256, plan)
        self.confirm(mine, sha256)
        return mine

    def finish(self, deployment, outcome, file_id):
        if outcome == "sent":
            self.status(deployment, "success", f"{self.name} file {file_id}")
        elif outcome == "not-sent":
            self.status(deployment, "failure", f"Nothing was kept by {self.name}; it may be sent again")
        else:
            self.status(deployment, "error", f"Unknown whether {self.name} has the file")

    def resolve(self, listed):
        for upload in self.unknown(self.uploads()):
            if upload["version"] in listed:
                self.status(upload["id"], "success", "Nexus lists the file by now")
                print(f"Recorded v{upload['version']} as sent: Nexus lists it by now.")

    def settle(self, found, who, sha256):
        if self.site == "nexus" and found == "sent":
            fail("Nexus is asked directly: run this version again without `found`, "
                 "and it is recorded once Nexus lists it")
        if found not in ("sent", "not-sent"):
            fail(f"FOUND must be sent or not-sent, got {found!r}")
        mine = [u for u in self.uploads() if u["version"] == self.version]
        unknown = [u["id"] for u in mine if not u["states"] & DONE]
        if not unknown and found == "sent" and not any("success" in u["states"] for u in mine):
            unknown = [self.create(sha256)]  # someone uploaded it on CurseForge's own site
        if not unknown:
            fail(f"v{self.version} has no upload with an unknown end, so there is nothing to record")
        for upload in unknown:
            if found == "sent":
                self.status(upload, "success", f"{who} found the file on {self.name}")
            else:
                self.status(upload, "failure", f"{who} found no file on {self.name}; it may be sent again")
        print(f"Recorded v{self.version} as {found}.")


def main(argv, environ=os.environ, fetch=default_fetch):
    if len(argv) != 2 or argv[0] not in SITES or argv[1] not in ("check", "resolve", "start", "finish", "settle") \
            or argv == ["curseforge", "resolve"]:
        raise SystemExit(__doc__)
    site, command = argv
    record = Record(site, environ, fetch)
    if command == "check":
        uploads = record.uploads()
        state = record.state(environ["SHA256"], uploads)
        unresolved = " ".join(sorted({u["version"] for u in record.unknown(uploads)}))
        write_env_file("GITHUB_OUTPUT", f"state={state}\nunresolved={unresolved}")
        print(f"{record.name} upload record of v{record.version}: {state}")
        # Nexus can still say whether the file arrived, so its next step decides.
        if state == "unknown" and site == "curseforge":
            record.stop_unless_clear(state, uploads)
    elif command == "resolve":
        record.resolve(environ["LISTED"].split())
    elif command == "start":
        write_env_file("GITHUB_OUTPUT", f"deployment={record.start(environ['SHA256'], environ['PLAN'])}")
    elif command == "finish":
        record.finish(environ["DEPLOYMENT"], environ.get("OUTCOME"), environ.get("FILE_ID"))
    else:
        record.settle(environ.get("FOUND"), environ.get("GITHUB_ACTOR", "someone"), environ.get("SHA256"))


if __name__ == "__main__":
    main(sys.argv[1:])
