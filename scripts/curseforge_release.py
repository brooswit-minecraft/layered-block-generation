#!/usr/bin/env python3
"""CurseForge steps of the Layered Block Generation release (.github/workflows/curseforge-publish.yml).

Sends the jar of an existing GitHub release to CurseForge through the official upload API
(https://support.curseforge.com/support/solutions/articles/9000197321-curseforge-api). Nothing is
rebuilt: the file is the GitHub release asset, checked against GitHub's own digest first.

  curseforge_release.py plan RELEASE_JSON DIR   checks the release and its jar and prints what would
                                                be sent, and which required mods have no verified
                                                CurseForge project yet. Never contacts CurseForge,
                                                needs no token.
  curseforge_release.py send RELEASE_JSON DIR   runs the same checks, then uploads once. Needs
                                                curseforge_publishing=enabled, a verified project
                                                for every mod the jar names, CURSEFORGE_TOKEN and
                                                APPROVED_SHA256 (the hash the plan step printed).

RELEASE_JSON is GitHub's API record of the release; DIR holds its downloaded assets.
Environment: VERSION, and for `send` also CURSEFORGE_TOKEN and APPROVED_SHA256.

What the official API can't do, so this script can't either: list a project's files, name the
project behind an ID, or return the hash of what it received. A person checks those on CurseForge,
which is why every upload is held for a manual release there.
"""
import hashlib
import io
import json
import os
import re
import sys
import tomllib
import uuid
import zipfile
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import HTTPRedirectHandler, Request, build_opener

SITE = "https://minecraft.curseforge.com"
USER_AGENT = "brooswit-minecraft/layered-block-generation-release"
# Every mod entry in the jar. The first one names the jar file.
MOD_IDS = ("smoothslopes",)
MOD_ID = MOD_IDS[0]
MOD_NAME = "Layered Block Generation"
MINECRAFT = "1.21.1"
# CurseForge's names for the Minecraft version, the loader and the sides the mod runs on.
GAME_VERSION_NAMES = [MINECRAFT, "NeoForge", "Client", "Server"]
# Mods in neoforge.mods.toml that are game versions on CurseForge, not related projects.
PLATFORM = {"minecraft", "neoforge"}
RELATION_TYPES = {"required": "requiredDependency", "optional": "optionalDependency",
                  "incompatible": "incompatible"}
# Mod id -> (slug, project number) on CurseForge, for each mod the jar's neoforge.mods.toml names besides
# PLATFORM. Copy both values from the project's own page, never from a guess. A mod missing here blocks
# `send`. layeredslopes (Layered Blocks) has no CurseForge project yet: add it once its listing is approved.
CURSEFORGE_PROJECTS = {}
SETTINGS = ("curseforge_publishing", "curseforge_project_id", "curseforge_project_slug")
DEFAULT_SETTINGS_FILE = Path(__file__).resolve().parents[1] / "distribution.properties"
VERSION_RE = re.compile(r"^\d+\.\d+\.\d+(-[0-9A-Za-z.]+)?$")


def fail(message):
    raise SystemExit(f"::error::{message}")


def read_settings(text):
    """The checked-in CurseForge settings. Anything missing, doubled or half filled in fails."""
    found = {key: [] for key in SETTINGS}
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        if sep and key.strip() in found:
            found[key.strip()].append(value.strip())
    for key, values in found.items():
        if len(values) != 1:
            fail(f"distribution.properties must set {key} exactly once (found {len(values)})")
    switch, project, slug = (found[key][0] for key in SETTINGS)
    if switch not in ("enabled", "disabled"):
        fail(f"curseforge_publishing must be enabled or disabled, not {switch!r}")
    if project and not re.fullmatch(r"[1-9][0-9]*", project):
        fail(f"curseforge_project_id must be the project's number, not {project!r}")
    if slug and not re.fullmatch(r"[a-z0-9]+(-[a-z0-9]+)*", slug):
        fail(f"curseforge_project_slug doesn't look like a CurseForge slug: {slug!r}")
    if switch == "enabled" and not (project and slug):
        fail("curseforge_publishing is enabled without both curseforge_project_id and curseforge_project_slug")
    return {"enabled": switch == "enabled", "project": project, "slug": slug}


def release_type(prerelease, version):
    """CurseForge's release, beta or alpha for a GitHub release.

    GitHub only knows prerelease or not. A prerelease is alpha when its version says so, else beta.
    """
    suffix = version.partition("-")[2]
    if not prerelease:
        if suffix:
            fail(f"v{version} has a prerelease version but GitHub marks it as a full release. "
                 "Correct the GitHub release first.")
        return "release"
    return "alpha" if suffix.lower().startswith("alpha") else "beta"


def check_release(release, version, directory):
    """Returns the release's jar bytes, after checking they are what GitHub published."""
    if not VERSION_RE.match(version):
        fail(f"version must look like 0.5.1, got {version!r}")
    if release.get("tag_name") != f"v{version}":
        fail(f"GitHub returned the release {release.get('tag_name')!r}, expected 'v{version}'")
    if release.get("draft") is not False:
        fail(f"the GitHub release v{version} is a draft, not a published release")
    if not isinstance(release.get("prerelease"), bool):
        fail("GitHub's record doesn't say whether this is a prerelease")
    name = f"{MOD_ID}-{version}.jar"
    assets = {asset.get("name"): asset for asset in release.get("assets", [])}
    if name not in assets:
        fail(f"the GitHub release v{version} has no {name}")
    jar = (Path(directory) / name).read_bytes()
    published = assets[name].get("digest") or ""
    if not published.startswith("sha256:"):
        fail(f"GitHub gives no sha256 for {name}, so the download can't be checked")
    actual = hashlib.sha256(jar).hexdigest()
    if published != f"sha256:{actual}":
        fail(f"{name} is not the file GitHub published: {published} there, sha256:{actual} here")
    # Releases made before checksum files have only GitHub's own digest.
    if f"{name}.sha512" in assets:
        fields = (Path(directory) / f"{name}.sha512").read_text(encoding="utf-8").split()
        if fields != [hashlib.sha512(jar).hexdigest(), name]:
            fail(f"{name} doesn't match the published {name}.sha512")
    return jar


def check_jar(jar, version):
    """Checks the jar's own metadata and returns its dependencies on other mods."""
    try:
        with zipfile.ZipFile(io.BytesIO(jar)) as archive:
            toml = tomllib.loads(archive.read("META-INF/neoforge.mods.toml").decode("utf-8"))
    except (zipfile.BadZipFile, KeyError, UnicodeDecodeError, tomllib.TOMLDecodeError) as error:
        fail(f"the jar has no readable META-INF/neoforge.mods.toml ({error})")
    mods = [(mod.get("modId"), mod.get("version")) for mod in toml.get("mods", [])]
    if mods != [(mod, version) for mod in MOD_IDS]:
        fail(f"the jar holds {mods}, expected {', '.join(MOD_IDS)} at {version}")
    related = {}
    for mod in MOD_IDS:
        dependencies = toml.get("dependencies", {}).get(mod, [])
        required = {d.get("modId"): d.get("versionRange") for d in dependencies if d.get("type") == "required"}
        if required.get("minecraft") != f"[{MINECRAFT}]":
            fail(f"{mod} is for Minecraft {required.get('minecraft')!r}, expected '[{MINECRAFT}]'")
        if "neoforge" not in required:
            fail(f"{mod} doesn't require NeoForge")
        for dependency in dependencies:
            other = dependency.get("modId")
            if other in PLATFORM or other in MOD_IDS:
                continue
            if related.setdefault(other, dependency).get("type") != dependency.get("type"):
                fail(f"the jar's mods disagree on whether {other} is required")
    return list(related.values())


def relations(dependencies, projects=None):
    """CurseForge relations for the jar's dependencies, and the mods that have no verified project."""
    projects = CURSEFORGE_PROJECTS if projects is None else projects
    result, missing = [], []
    for dependency in dependencies:
        mod, kind = dependency.get("modId"), dependency.get("type")
        if kind not in RELATION_TYPES:
            fail(f"no CurseForge relation matches {mod}'s dependency type {kind!r}")
        if mod not in projects:
            missing.append(mod)
            continue
        slug, project = projects[mod]
        result.append({"slug": slug, "projectID": project, "type": RELATION_TYPES[kind]})
    return result, missing


def build_metadata(release, version, related):
    changelog = (release.get("body") or "").strip()
    if not changelog:
        fail(f"the GitHub release v{version} has no notes, and CurseForge asks for a changelog")
    metadata = {
        "changelog": changelog,
        "changelogType": "markdown",
        "displayName": f"{MOD_NAME} {version}",
        "gameVersionNames": GAME_VERSION_NAMES,
        "releaseType": release_type(release["prerelease"], version),
        # Approved files wait for a person to press release on CurseForge.
        "isMarkedForManualRelease": True,
    }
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


class NoRedirect(HTTPRedirectHandler):
    """A redirect would carry the token to another address, so it counts as a failure."""

    def redirect_request(self, *args, **kwargs):
        return None


def default_fetch(request, timeout):
    return build_opener(NoRedirect).open(request, timeout=timeout)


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
    unknown = ("It is unknown whether CurseForge kept the file. Look at the project's Files page before "
               "running this again; it is not retried.")
    try:
        with fetch(request, timeout=300) as response:
            status, body = response.status, response.read()
    except HTTPError as error:
        if 400 <= error.code <= 499:
            fail(f"CurseForge refused the upload (HTTP {error.code}): {describe_error(error)}")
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


def describe_error(error):
    """One printable line of CurseForge's answer, so it can't start a workflow command."""
    text = error.read(500).decode("utf-8", "replace")
    return " ".join("".join(c if c.isprintable() else " " for c in text).split()) or "no reason given"


def summary(settings, version, jar, metadata, missing):
    related = metadata.get("relations", {}).get("projects", [])
    where = f"{settings['slug']} ({settings['project']})" if settings["project"] else "not set yet"
    return "\n".join([
        f"- File: `{MOD_ID}-{version}.jar`, the GitHub release's own jar, {len(jar)} bytes",
        f"- sha256: `{hashlib.sha256(jar).hexdigest()}` (same as GitHub's)",
        f"- sha512: `{hashlib.sha512(jar).hexdigest()}`",
        f"- CurseForge project: {where}",
        f"- Game versions: {', '.join(metadata['gameVersionNames'])}",
        f"- Release type: {metadata['releaseType']}",
        "- Relations: " + (", ".join(f"{r['slug']} ({r['type']})" for r in related) or "none"),
        *([f"- **Can't be sent yet:** no verified CurseForge project for {', '.join(missing)}"] if missing else []),
        "- After approval: held until someone releases it on CurseForge",
    ])


def write_env_file(environ, variable, text):
    if environ.get(variable):
        with open(environ[variable], "a", encoding="utf-8") as out:
            out.write(text + "\n")


def main(argv, environ=os.environ, settings_file=DEFAULT_SETTINGS_FILE, fetch=default_fetch):
    if len(argv) != 3 or argv[0] not in ("plan", "send"):
        raise SystemExit(__doc__)
    command, release_file, directory = argv
    settings = read_settings(Path(settings_file).read_text(encoding="utf-8"))
    version = environ["VERSION"]
    release = json.loads(Path(release_file).read_text(encoding="utf-8"))
    jar = check_release(release, version, directory)
    related, missing = relations(check_jar(jar, version))
    metadata = build_metadata(release, version, related)
    sha256 = hashlib.sha256(jar).hexdigest()
    details = summary(settings, version, jar, metadata, missing)
    if command == "plan":
        state = "enabled" if settings["enabled"] else "disabled in distribution.properties"
        text = (f"### {MOD_NAME} {version}: checked, not sent to CurseForge\n\n"
                f"CurseForge publishing is {state}.\n\n{details}")
        print(text)
        write_env_file(environ, "GITHUB_STEP_SUMMARY", text)
        sendable = settings["enabled"] and not missing
        write_env_file(environ, "GITHUB_OUTPUT", f"sha256={sha256}\nsendable={str(sendable).lower()}")
        return
    if not settings["enabled"]:
        fail("CurseForge publishing is disabled in distribution.properties. Nothing was sent.")
    if missing:
        fail(f"the jar names {', '.join(missing)}, with no verified project in CURSEFORGE_PROJECTS. Nothing was sent.")
    if environ.get("APPROVED_SHA256") != sha256:
        fail("the jar isn't the one checked before approval. Nothing was sent.")
    token = environ.get("CURSEFORGE_TOKEN")
    if not token:
        fail("the curseforge environment has no CURSEFORGE_TOKEN secret. Nothing was sent.")
    check_game_versions(token, fetch)
    file_id = upload(settings["project"], metadata, f"{MOD_ID}-{version}.jar", jar, token, fetch)
    text = (f"### {MOD_NAME} {version}: CurseForge received the file as {file_id}\n\n"
            "It is not public yet. CurseForge's moderators review it, then someone releases it on CurseForge. "
            "The upload API can't read the file back, so download it from CurseForge and compare its sha256 "
            f"with this one before releasing it.\n\n{details}")
    print(text)
    write_env_file(environ, "GITHUB_STEP_SUMMARY", text)


if __name__ == "__main__":
    main(sys.argv[1:])
