#!/usr/bin/env python3
"""Nexus Mods steps of a release (.github/workflows/nexus-publish.yml).

The upload itself is done by Nexus's own Nexus-Mods/upload-action. That action always adds a new
version, never looks for an existing one and doesn't retry, so these steps stand around it:

  nexus_release.py plan RELEASE_JSON DIR      checks the release and prints what would be sent. Never
                                              contacts Nexus, needs no key.
  nexus_release.py prepare RELEASE_JSON DIR   the same checks, then asks Nexus whether the file ID
                                              belongs to the mod, whether the version is already there,
                                              whether the mods it requires are there
                                              and whether earlier unclear uploads arrived after all.
                                              Writes the zip, the action's inputs and `listed`.
  nexus_release.py finish RELEASE_JSON DIR    asks Nexus what is really there now, whatever the action
                                              said, then adds the changelog and requirements if missing.
                                              Writes `outcome`: sent (with file_id) or unknown.

An upload that Nexus doesn't list a while later is unknown, not failed: it may still appear, and the API
documents no way to make a repeated upload harmless. upload_record.py keeps that, and nothing more is sent
to the page until Nexus lists the file or a person has settled it.

All reads and writes use the official v3 API, https://api.nexusmods.com/openapi.yaml.
Environment: VERSION; for prepare and finish NEXUSMODS_API_KEY and APPROVED_PLAN (the hash the plan step
wrote, over the page, the file, the required mods, the notes and the commit of this code); for prepare also NEWEST (whether
this is the newest full release at this moment), and RECORD and UNRESOLVED (upload_record.py's answers).
"""
import hashlib
import io
import json
import os
import re
import sys
import time
import zipfile
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request

from distribution import (MOD_NAME, NEXUS_LINES, OFF_NEXUS, SETTINGS_FILE, USER_AGENT, check_jar, check_release,
                          check_seal, default_fetch, fail, jar_name, printable, release_notes, release_type, seal,
                          site_settings, write_env_file)

API = "https://api.nexusmods.com/v3"
GAME = "minecraft"


def read_settings(text):
    """The checked-in Nexus settings, with each required mod's page number and file ID under `places`."""
    values = site_settings("nexus", text)
    return {"enabled": values["nexus_publishing"] == "enabled", "mod": values["nexus_mod_id"],
            "file": values["nexus_file_id"],
            "places": {mod: tuple(values[line] for line in lines) for mod, lines in NEXUS_LINES.items()}}


def make_zip(jar, name):
    """A zip holding only the untouched jar. The same jar always gives the same zip."""
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_STORED) as archive:
        archive.writestr(zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0)), jar)
    with zipfile.ZipFile(io.BytesIO(out.getvalue())) as archive:
        if archive.namelist() != [name] or archive.read(name) != jar:
            fail("the zip doesn't hold exactly the GitHub jar")
    return out.getvalue()


def required_files(dependencies, places, off_nexus=OFF_NEXUS):
    """(mod, page number, file ID, lowest version) for each required mod that is on Nexus."""
    result = []
    for dependency in dependencies:
        mod = dependency.get("modId")
        if dependency.get("type") != "required" or mod in off_nexus:
            continue
        if mod not in places:
            fail(f"the jar requires {mod}, whose place on Nexus isn't in distribution.properties")
        lowest = re.fullmatch(r"\[(\d+(?:\.\d+)*),\)", dependency.get("versionRange") or "")
        if not lowest:
            fail(f"{mod}'s version range {dependency.get('versionRange')!r} isn't a plain minimum like [0.8.0,)")
        result.append((mod, *places[mod], lowest[1]))
    return result


def numbers(version):
    return tuple(map(int, version.split(".")))


class Nexus:
    def __init__(self, environ, fetch=default_fetch):
        self.key = environ.get("NEXUSMODS_API_KEY")
        if not self.key:
            fail("the nexus environment has no NEXUSMODS_API_KEY secret. Nothing was sent.")
        self.base = environ.get("NEXUSMODS_API_BASE") or API
        # Another address would receive the key. The offline test is the only exception.
        if self.base != API and not self.base.startswith("http://127.0.0.1:"):
            fail("NEXUSMODS_API_BASE is not Nexus's official address. Nothing was sent.")
        self.fetch = fetch

    def call(self, path, body=None, method=None):
        request = Request(self.base + path, method=method or ("POST" if body else "GET"),
                          data=json.dumps(body).encode() if body else None,
                          headers={"apikey": self.key, "User-Agent": USER_AGENT, "Content-Type": "application/json"})
        try:
            with self.fetch(request, timeout=60) as response:
                answer = response.read()
            return json.loads(answer) if answer.strip() else {}
        except HTTPError as error:
            reason = printable(error.read(500).decode("utf-8", "replace"))
            fail(f"Nexus answered {request.get_method()} {path} with HTTP {error.code}: {reason}")
        except (URLError, OSError, ValueError) as error:
            fail(f"no usable answer from Nexus to {request.get_method()} {path} ({type(error).__name__})")

    def versions(self, file):
        return self.call(f"/mod-files/{file}/versions")["data"]["versions"]

    def mod(self, page):
        """The API's own number for the mod whose page address ends in `page`."""
        return self.call(f"/games/{GAME}/mods/{page}")["data"]["id"]

    def changelog_exists(self, mod, version):
        page = 1
        while True:
            answer = self.call(f"/mods/{mod}/changelogs?page={page}&page_size=50")
            if any(same(entry["version"], version) for entry in answer["data"]):
                return True
            if not answer["data"] or page * 50 >= answer["meta"]["total_count"]:
                return False
            page += 1


def same(theirs, version):
    return theirs.strip().removeprefix("v") == version


def present(versions, version):
    """Nexus's entry for this version, in any category: an archived or removed one isn't sent again."""
    found = [v for v in versions if same(v["version"], version)]
    if len(found) > 1:
        fail(f"Nexus lists {version} {len(found)} times ({', '.join(v['id'] for v in found)}). "
             "A person has to sort it out.")
    return found[0] if found else None


def newer_listed(versions, version):
    """Whether Nexus already has a higher full version than this one."""
    return any(re.fullmatch(r"v?\d+\.\d+\.\d+", v["version"].strip())
               and numbers(v["version"].strip().removeprefix("v")) > numbers(version) for v in versions)


def action_inputs(release, version, sha256):
    """What the upload action is told. Its archive_existing_version is always off in the workflow, and
    update_mod_version is decided just before sending: see `prepare`."""
    kind = release_type(release["prerelease"], version)
    return {
        "version": version,
        "display_name": f"{MOD_NAME} {version}",
        "description": f"The GitHub release's own jar, unchanged. Jar sha256: {sha256}",
        # Nexus has no alpha or beta mark, so a prerelease stays out of the main files.
        "category": "main" if kind == "release" else "optional",
    }


def fitting(nexus, file, lowest):
    """The lowest version Nexus offers of a file that is at least `lowest`, or None."""
    fits = [v for v in nexus.versions(file) if re.fullmatch(r"\d+(\.\d+)*", v["version"])
            and v["category"] in ("main", "optional", "old_version", "archived")
            and numbers(v["version"]) >= numbers(lowest)]
    return min(fits, key=lambda v: numbers(v["version"]), default=None)


def belongs(nexus, file, mod):
    return file in [f["id"] for f in nexus.call(f"/mods/{mod}/files")["data"]["mod_files"]]


def require(nexus, uploaded, needed, say):
    """Sets the uploaded version's required files, unless it already has some."""
    if not needed:
        return
    path = f"/mod-file-versions/{uploaded}/dependencies/ranges"
    if nexus.call(path)["data"]["dependency_definitions"]:
        say("Requirements: already set on Nexus, left as they are")
        return
    definitions = []
    for mod, _, file, lowest in needed:
        first = fitting(nexus, file, lowest)
        if not first:
            fail(f"Nexus has no {mod} {lowest} or newer to require. The uploaded file has no requirement yet.")
        definitions.append({"ranges": [{"min_version_id": first["id"], "max_version_id": None}]})
        say(f"Requirement: {mod} {first['version']} or newer")
    nexus.call(path, {"dependency_definitions": definitions}, "PUT")


def prepare(nexus, settings, version, needed, environ, say):
    """Asks Nexus before anything is sent. Returns whether to send, and whether it becomes the page's version."""
    mod = nexus.mod(settings["mod"])
    if not belongs(nexus, settings["file"], mod):
        fail(f"nexus_file_id {settings['file']} is not a file of mod {settings['mod']}. Nothing was sent.")
    versions, unresolved = nexus.versions(settings["file"]), environ["UNRESOLVED"].split()
    listed = [v for v in unresolved if present(versions, v)]
    write_env_file("GITHUB_OUTPUT", f"listed={' '.join(listed)}")
    missing = [v for v in unresolved if v not in listed]
    if missing:
        fail(f"an earlier upload of {', '.join(missing)} had no clear end, and Nexus doesn't list it yet. It may still "
             "appear, so nothing was sent. Run this again later: it asks again. If the file is not coming, see "
             "\"When something goes wrong\" in docs/publishing-setup.md.")
    there = present(versions, version)
    if there:
        say(f"{version} is already on Nexus as {there['id']}, so it is not sent again")
        return False, False
    if environ["RECORD"] == "sent":
        fail(f"{version} was sent to Nexus before, but Nexus doesn't list it now. Nothing was sent. "
             "A person has to look.")
    if environ["RECORD"] not in ("clear", "unknown"):
        fail(f"the upload record says {environ['RECORD']!r}. Nothing was sent.")
    # Looked up before the upload, so a file never lands on Nexus without what it needs.
    for other, page, file, lowest in needed:
        if not belongs(nexus, file, nexus.mod(page)):
            fail(f"file ID {file} is not a file of {other}'s page {page}. Nothing was sent.")
        if not fitting(nexus, file, lowest):
            fail(f"Nexus has no {other} {lowest} or newer yet, which {version} requires. Nothing was sent.")
    say(f"{version} is not on Nexus yet")
    newest = environ.get("NEWEST") == "true" and "-" not in version and not newer_listed(versions, version)
    say(f"Becomes the page's version: {'yes' if newest else 'no, it is not the newest full release'}")
    return True, newest


def finish(nexus, settings, release, version, needed, action_result, say, wait=time.sleep, tries=6):
    write_env_file("GITHUB_OUTPUT", "outcome=unknown")
    found = None
    for attempt in range(tries):
        if attempt:
            wait(15)
        found = present(nexus.versions(settings["file"]), version)
        if found:
            break
    if not found:
        fail(f"Nexus doesn't list {version} (the upload step ended with: {action_result}). It may still appear, so "
             "this is recorded as unknown and nothing more is sent to the page until that is settled. Run this again "
             "later: it asks Nexus again and doesn't send twice. See docs/publishing-setup.md.")
    write_env_file("GITHUB_OUTPUT", f"outcome=sent\nfile_id={found['id']}")
    if action_result == "failure":
        say("The upload step reported an error, but Nexus does list the file. It is not sent again.")
    say(f"Nexus file version: {found['id']} ({found['category']}, scan {found['security_scan_status']})")
    require(nexus, found["id"], needed, say)
    mod = nexus.mod(settings["mod"])
    # Nexus adds to a version's changelog instead of replacing it, so only a missing one is written.
    if nexus.changelog_exists(mod, version):
        say("Changelog: already on Nexus")
    else:
        nexus.call(f"/mods/{mod}/changelogs", {"version": version, "changelog": release_notes(release, version)})
        say("Changelog: added")
    if found["security_scan_status"] == "quarantined":
        fail(f"Nexus quarantined {version}. Its owner has to look at the file on Nexus.")


def main(argv, environ=os.environ, settings_file=SETTINGS_FILE, fetch=default_fetch, wait=time.sleep):
    if len(argv) != 3 or argv[0] not in ("plan", "prepare", "finish"):
        raise SystemExit(__doc__)
    command, release_file, directory = argv
    settings = read_settings(Path(settings_file).read_text(encoding="utf-8"))
    version = environ["VERSION"]
    release = json.loads(Path(release_file).read_text(encoding="utf-8"))
    jar = check_release(release, version, directory)
    needed = required_files(check_jar(jar, version), settings["places"])
    notes = release_notes(release, version)
    sha256 = hashlib.sha256(jar).hexdigest()
    inputs = action_inputs(release, version, sha256)
    archive = make_zip(jar, jar_name(version))
    plan = {"site": "nexus", "mod": settings["mod"], "file": settings["file"], "jar": sha256,
            "zip": hashlib.sha256(archive).hexdigest(), "inputs": inputs, "changelog": notes, "requires": needed}
    lines = []

    def say(line):
        print(line)
        lines.append(f"- {line}")

    title = {"plan": "checked, not sent to Nexus", "prepare": "Nexus looked at before sending",
             "finish": "on Nexus"}[command]
    try:
        if command == "plan":
            say(f"Nexus publishing: {'enabled' if settings['enabled'] else 'disabled in distribution.properties'}")
            say(f"File: a zip holding only `{jar_name(version)}`, the GitHub release's own jar")
            say(f"Jar sha256: `{sha256}` (same as GitHub's)")
            say(f"Zip sha256: `{hashlib.sha256(archive).hexdigest()}`")
            say(f"Nexus page: mod {settings['mod'] or 'not set yet'}, file ID {settings['file'] or 'not set yet'}")
            say(f"Category: {inputs['category']}")
            say("Page version: changed only if this is still the newest full release when it is sent")
            say("Requires: " + (", ".join(f"{mod} {low} or newer (page {page or 'not set yet'}, file ID "
                                          f"{file or 'not set yet'})" for mod, page, file, low in needed)
                                or "no other mod on Nexus"))
            if OFF_NEXUS:
                say(f"Not on Nexus, so the page's owner lists it by hand: {', '.join(sorted(OFF_NEXUS))}")
            enabled = str(settings["enabled"]).lower()
            write_env_file("GITHUB_OUTPUT", f"sha256={sha256}\nplan={seal(plan)}\nenabled={enabled}")
            return
        if not settings["enabled"]:
            fail("Nexus publishing is disabled in distribution.properties. Nothing was sent.")
        check_seal(plan, environ.get("APPROVED_PLAN"))
        nexus = Nexus(environ, fetch)
        if command == "finish":
            finish(nexus, settings, release, version, needed, environ.get("ACTION_RESULT"), say, wait)
            return
        if environ.get("RUNNER_DEBUG") == "1":
            fail("debug logging is on, and the upload action would write its request headers to the log. "
                 "Run this again without debug logging. Nothing was sent.")
        send, newest = prepare(nexus, settings, version, needed, environ, say)
        target = Path(directory) / f"{jar_name(version).removesuffix('.jar')}.zip"
        target.write_bytes(archive)
        outputs = {**inputs, "update_mod_version": str(newest).lower(), "send": str(send).lower(),
                   "file_id": settings["file"], "filename": str(target)}
        write_env_file("GITHUB_OUTPUT", "\n".join(f"{key}={value}" for key, value in outputs.items()))
    except SystemExit as stopped:
        title = "stopped"
        lines.append(f"- {str(stopped).removeprefix('::error::')}")
        raise
    finally:
        write_env_file("GITHUB_STEP_SUMMARY", f"### {MOD_NAME} {version}: {title}\n\n" + "\n".join(lines))


if __name__ == "__main__":
    main(sys.argv[1:])
