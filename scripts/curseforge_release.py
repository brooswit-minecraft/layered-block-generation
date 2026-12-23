#!/usr/bin/env python3
"""CurseForge steps of a release (.github/workflows/curseforge-publish.yml).

Sends the jar of an existing GitHub release to CurseForge through the official upload API
(https://support.curseforge.com/support/solutions/articles/9000197321-curseforge-api). Nothing is
rebuilt: the file is the GitHub release asset, checked against GitHub's own digest first.

  curseforge_release.py plan RELEASE_JSON DIR   checks the release and its jar and prints what would
                                                be sent. Never contacts CurseForge, needs no token.
  curseforge_release.py send RELEASE_JSON DIR   runs the same checks, then uploads once. Needs
                                                curseforge_publishing=enabled, CURSEFORGE_TOKEN and
                                                APPROVED_PLAN (the hash the plan step wrote).

RELEASE_JSON is GitHub's API record of the release; DIR holds its downloaded assets.
Environment: VERSION, and for `send` also CURSEFORGE_TOKEN and APPROVED_PLAN. The plan's hash covers the
project, the jar, every word of the metadata and the commit of this code, so `send` can't differ from it.
`send` writes the output `outcome`: sent (with file_id), not-sent, or unknown when CurseForge may have
kept a file without saying so. upload_record.py turns that into the lasting record.

What the official API can't do, so this script can't either: list a project's files, name the
project behind an ID, or return the hash of what it received. A person checks the first ones before
switching this on, and can compare the public download afterwards.
"""
import hashlib
import json
import os
import re
import sys
import uuid
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request

from distribution import (CURSEFORGE_LINES, MINECRAFT, MOD_NAME, SETTINGS_FILE, USER_AGENT, check_jar, check_release,
                          check_seal, default_fetch, fail, jar_name, printable, release_notes, release_type, seal,
                          site_settings, write_env_file)

SITE = "https://minecraft.curseforge.com"
# CurseForge's names for the Minecraft version, the loader and the sides the mod runs on.
GAME_VERSION_NAMES = [MINECRAFT, "NeoForge", "Client", "Server"]
RELATION_TYPES = {"required": "requiredDependency", "optional": "optionalDependency",
                  "incompatible": "incompatible"}
# Answers that mean CurseForge turned the request down. Any other failure may hide a kept file.
REFUSED = {400, 401, 403, 404, 413, 415, 422, 429}


class Refused(SystemExit):
    """CurseForge said no, so no file was kept."""


def read_settings(text):
    """The checked-in CurseForge settings, with each other mod's project number and slug under `places`."""
    values = site_settings("curseforge", text)
    return {"enabled": values["curseforge_publishing"] == "enabled", "project": values["curseforge_project_id"],
            "slug": values["curseforge_project_slug"],
            "places": {mod: tuple(values[line] for line in lines) for mod, lines in CURSEFORGE_LINES.items()}}


def relations(dependencies, places):
    """CurseForge relations for the jar's dependencies. Only a plan can hold one that isn't filled in yet."""
    result = []
    for dependency in dependencies:
        mod, kind = dependency.get("modId"), dependency.get("type")
        if kind not in RELATION_TYPES:
            fail(f"no CurseForge relation matches {mod}'s dependency type {kind!r}")
        if mod not in places:
            fail(f"the jar names {mod}, whose CurseForge project isn't in distribution.properties")
        project, slug = places[mod]
        result.append({"slug": slug, "projectID": int(project) if project else None, "type": RELATION_TYPES[kind]})
    return result


def build_metadata(release, version, dependencies, places):
    metadata = {
        "changelog": release_notes(release, version),
        "changelogType": "markdown",
        "displayName": f"{MOD_NAME} {version}",
        "gameVersionNames": GAME_VERSION_NAMES,
        "releaseType": release_type(release["prerelease"], version),
        # Public as soon as CurseForge's moderators approve it; nobody has to press release.
        "isMarkedForManualRelease": False,
    }
    related = relations(dependencies, places)
    if related:
        metadata["relations"] = {"projects": related}
    return metadata


def encode_multipart(metadata, name, jar, boundary):
    return b"".join([
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"metadata\"\r\n"
        "Content-Type: application/json; charset=utf-8\r\n\r\n".encode(),
        json.dumps(metadata).encode("utf-8"),
        f"\r\n--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{name}\"\r\n"
        "Content-Type: application/java-archive\r\n\r\n".encode(),
        jar,
        f"\r\n--{boundary}--\r\n".encode(),
    ])


def check_game_versions(token, fetch=default_fetch):
    """Read-only call before the upload: the token works and CurseForge knows every version name."""
    request = Request(f"{SITE}/api/game/versions", headers={"X-Api-Token": token, "User-Agent": USER_AGENT})
    try:
        with fetch(request, timeout=30) as response:
            known = {entry["name"] for entry in json.load(response)}
    except HTTPError as error:
        fail(f"CurseForge refused the game version list (HTTP {error.code}). Nothing was sent.")
    except (URLError, OSError, ValueError, KeyError, TypeError) as error:
        fail(f"CurseForge's game version list couldn't be read ({type(error).__name__}). Nothing was sent.")
    missing = [name for name in GAME_VERSION_NAMES if name not in known]
    if missing:
        fail(f"CurseForge has no game version named {', '.join(missing)}. Nothing was sent.")


def upload(project, metadata, name, jar, token, fetch=default_fetch):
    """Uploads once and returns CurseForge's file id. Never retries: a lost answer may hide a sent file."""
    boundary = uuid.uuid4().hex
    request = Request(f"{SITE}/api/projects/{project}/upload-file", method="POST",
                      data=encode_multipart(metadata, name, jar, boundary),
                      headers={"X-Api-Token": token, "User-Agent": USER_AGENT,
                               "Content-Type": f"multipart/form-data; boundary={boundary}"})
    unknown = ("It is unknown whether CurseForge kept the file. It is not retried, and this "
               "version won't be sent again until someone looks at the project's Files page and records what is there "
               "(docs/publishing-setup.md).")
    try:
        with fetch(request, timeout=300) as response:
            status, body = response.status, response.read()
    except HTTPError as error:
        if error.code in REFUSED:
            reason = printable(error.read(500).decode("utf-8", "replace")) or "no reason given"
            raise Refused(f"::error::CurseForge refused the upload (HTTP {error.code}): {reason}")
        fail(f"CurseForge answered the upload with HTTP {error.code}. {unknown}")
    except (URLError, OSError) as error:
        fail(f"no answer to the upload ({type(error).__name__}). {unknown}")
    try:
        file_id = json.loads(body)["id"]
    except (ValueError, KeyError, TypeError):
        file_id = None
    if status != 200 or type(file_id) is not int or file_id <= 0:
        fail(f"CurseForge's answer (HTTP {status}) has no file id. {unknown}")
    return file_id


def summary(settings, version, jar, metadata, dependencies):
    related = metadata.get("relations", {}).get("projects", [])
    where = f"{settings['slug']} ({settings['project']})" if settings["project"] else "not set yet"
    return "\n".join([
        f"- File: `{jar_name(version)}`, the GitHub release's own jar, {len(jar)} bytes",
        f"- sha256: `{hashlib.sha256(jar).hexdigest()}` (same as GitHub's)",
        f"- sha512: `{hashlib.sha512(jar).hexdigest()}`",
        f"- CurseForge project: {where}",
        f"- Game versions: {', '.join(metadata['gameVersionNames'])}",
        f"- Release type: {metadata['releaseType']}",
        "- Relations: " + (", ".join(f"{d['modId']} as {r['slug'] or 'not set yet'} ({r['type']})"
                                     for d, r in zip(dependencies, related)) or "none, the jar needs no other mod"),
        "- Public once CurseForge's moderators approve it",
    ])


def main(argv, environ=os.environ, settings_file=SETTINGS_FILE, fetch=default_fetch):
    if len(argv) != 3 or argv[0] not in ("plan", "send"):
        raise SystemExit(__doc__)
    command, release_file, directory = argv
    settings = read_settings(Path(settings_file).read_text(encoding="utf-8"))
    version = environ["VERSION"]
    release = json.loads(Path(release_file).read_text(encoding="utf-8"))
    jar = check_release(release, version, directory)
    dependencies = check_jar(jar, version)
    metadata = build_metadata(release, version, dependencies, settings["places"])
    sha256 = hashlib.sha256(jar).hexdigest()
    details = summary(settings, version, jar, metadata, dependencies)
    plan = {"site": "curseforge", "project": settings["project"], "slug": settings["slug"], "version": version,
            "jar": sha256, "metadata": metadata}
    if command == "plan":
        state = "enabled" if settings["enabled"] else "disabled in distribution.properties"
        text = (f"### {MOD_NAME} {version}: checked, not sent to CurseForge\n\n"
                f"CurseForge publishing is {state}.\n\n{details}")
        print(text)
        write_env_file("GITHUB_STEP_SUMMARY", text)
        enabled = str(settings["enabled"]).lower()
        write_env_file("GITHUB_OUTPUT", f"sha256={sha256}\nplan={seal(plan)}\nenabled={enabled}")
        return
    outcome = "not-sent"
    try:
        if not settings["enabled"]:
            fail("CurseForge publishing is disabled in distribution.properties. Nothing was sent.")
        check_seal(plan, environ.get("APPROVED_PLAN"))
        token = environ.get("CURSEFORGE_TOKEN")
        if not token:
            fail("the curseforge environment has no CURSEFORGE_TOKEN secret. Nothing was sent.")
        check_game_versions(token, fetch)
        outcome = "unknown"
        file_id = upload(settings["project"], metadata, jar_name(version), jar, token, fetch)
        outcome = f"sent\nfile_id={file_id}"
    except Refused:
        outcome = "not-sent"
        raise
    finally:
        write_env_file("GITHUB_OUTPUT", f"outcome={outcome}")
    text = (f"### {MOD_NAME} {version}: CurseForge received the file as {file_id}\n\n"
            "It is not public yet: CurseForge's moderators review it first. The upload API can't read the file "
            f"back, so compare the sha256 of the public download with this one.\n\n{details}")
    print(text)
    write_env_file("GITHUB_STEP_SUMMARY", text)


if __name__ == "__main__":
    main(sys.argv[1:])
