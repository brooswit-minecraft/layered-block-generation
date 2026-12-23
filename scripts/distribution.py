#!/usr/bin/env python3
"""What the CurseForge and Nexus workflows share: which release may be sent, and the checks on its jar.

  distribution.py find     decides which GitHub release this workflow run is about and whether it asks
                           to send it. Needs GH_TOKEN, GITHUB_REPOSITORY, GITHUB_EVENT_NAME,
                           GITHUB_EVENT_PATH, GITHUB_REF and a checkout with all tags. Writes the
                           outputs version (empty when there is nothing to do) and send.
  distribution.py newest   says whether VERSION is the highest full release on GitHub right now. Needs
                           GH_TOKEN and GITHUB_REPOSITORY. Writes the output newest.
  distribution.py jar VERSION
                           prints the file name of that version's jar.
  distribution.py current SITE MAIN_DIR
                           stops unless main, as it is now in MAIN_DIR, still allows this run to send to
                           SITE: switched on, the same destination and the same publishing code. Only
                           reads MAIN_DIR, never runs it.

Only two things can start a send: the Release workflow finishing on main after a push to main of this
repository, or a run by hand on main. Everything else stops here, before any job with a credential.

This file is the same in every mod's repository. What differs is in distribution_mod.py.
"""
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import tomllib
import zipfile
from pathlib import Path
from urllib.request import HTTPRedirectHandler, Request, build_opener

from distribution_mod import MOD_IDS, MOD_NAME, OFF_NEXUS, OTHER_MODS, REPOSITORY

# The jar is named after its first mod.
MOD_ID = MOD_IDS[0]
MINECRAFT = "1.21.1"
# Mods in neoforge.mods.toml that are the platform, not other mods.
PLATFORM = {"minecraft", "neoforge"}
USER_AGENT = f"{REPOSITORY}-release"
VERSION_RE = re.compile(r"\d+\.\d+\.\d+(-[0-9A-Za-z.]+)?")
RELEASE_WORKFLOW = ".github/workflows/release.yml"
# The release workflow's own identity. A jar someone attached by hand was not built by it.
PUBLISHER = "github-actions[bot]"
ROOT = Path(__file__).resolve().parents[1]
SETTINGS_FILE = ROOT / "distribution.properties"
# Where each mod the jar names is on each site: mod id -> its lines in distribution.properties.
CURSEFORGE_LINES = {mod: (f"curseforge_{name}_project_id", f"curseforge_{name}_project_slug")
                    for mod, name in OTHER_MODS.items()}
NEXUS_LINES = {mod: (f"nexus_{name}_mod_id", f"nexus_{name}_file_id")
               for mod, name in OTHER_MODS.items() if mod not in OFF_NEXUS}
# Each site's lines in distribution.properties: its switch, this mod's destination, and the other mods' places.
SITE_SETTINGS = {"curseforge": ("curseforge_publishing", "curseforge_project_id", "curseforge_project_slug",
                                *(line for lines in CURSEFORGE_LINES.values() for line in lines)),
                 "nexus": ("nexus_publishing", "nexus_mod_id", "nexus_file_id",
                           *(line for lines in NEXUS_LINES.values() for line in lines))}
# The files a send job runs, besides the pinned actions.
SHARED_CODE = ("scripts/distribution.py", "scripts/distribution_mod.py", "scripts/download_release.sh",
               "scripts/upload_record.py")
SITE_CODE = {"curseforge": (".github/workflows/curseforge-publish.yml", "scripts/curseforge_release.py"),
             "nexus": (".github/workflows/nexus-publish.yml", "scripts/nexus_release.py")}


def fail(message):
    raise SystemExit(f"::error::{message}")


def write_env_file(variable, text):
    if os.environ.get(variable):
        with open(os.environ[variable], "a", encoding="utf-8") as out:
            out.write(text + "\n")


def printable(text):
    """One printable line of a site's answer, so it can't start a workflow command."""
    return " ".join("".join(c if c.isprintable() else " " for c in text).split())


class NoRedirect(HTTPRedirectHandler):
    """A redirect would carry a credential to another address, so it counts as a failure."""

    def redirect_request(self, *args, **kwargs):
        return None


def default_fetch(request, timeout):
    return build_opener(NoRedirect).open(request, timeout=timeout)


def read_properties(text, keys):
    """The values of `keys` in distribution.properties. A missing or doubled key fails."""
    found = {key: [] for key in keys}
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
    return [found[key][0] for key in keys]


def site_settings(site, text):
    """A site's lines by name. While its switch is on, a blank one fails: nothing is sent half set up."""
    values = dict(zip(SITE_SETTINGS[site], read_properties(text, SITE_SETTINGS[site])))
    switch = values[f"{site}_publishing"]
    if switch not in ("enabled", "disabled"):
        fail(f"{site}_publishing must be enabled or disabled, not {switch!r}")
    for key, value in values.items():
        if value and key.endswith("_id") and not re.fullmatch(r"[1-9][0-9]*", value):
            fail(f"{key} must be a number, not {value!r}")
        if value and key.endswith("_slug") and not re.fullmatch(r"[a-z0-9]+(-[a-z0-9]+)*", value):
            fail(f"{key} doesn't look like a slug: {value!r}")
    blank = [key for key, value in values.items() if not value]
    if switch == "enabled" and blank:
        fail(f"{site}_publishing is enabled without {', '.join(blank)}")
    return values


def code_revision():
    """The commit this code was checked out at."""
    return subprocess.run(["git", "rev-parse", "HEAD"], cwd=ROOT, check=True, capture_output=True,
                          text=True).stdout.strip()


def seal(plan):
    """One hash over everything a send depends on, including the commit whose code would send it."""
    whole = {**plan, "code": code_revision()}
    return hashlib.sha256(json.dumps(whole, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def check_seal(plan, approved):
    if not approved or seal(plan) != approved:
        fail("this isn't what the plan job checked: the release, its notes, the destination or the code changed "
             "since. Nothing was sent. Start a new run.")


def current(site, main, ours=ROOT):
    """Stops unless main still allows this send. Anything missing or unreadable there also stops."""
    main, keys = Path(main), SITE_SETTINGS[site]
    try:
        planned, now = [read_properties((root / "distribution.properties").read_text(encoding="utf-8"), keys)
                        for root in (ours, main)]
        changed = [name for name in (*SHARED_CODE, *SITE_CODE[site])
                   if (main / name).read_bytes() != (ours / name).read_bytes()]
    except (OSError, UnicodeDecodeError) as error:
        fail(f"main's current settings can't be read ({type(error).__name__}). Nothing was sent.")
    if now[0] != "enabled":
        fail(f"{keys[0]} is {now[0] or 'blank'} on main now. Nothing was sent.")
    if now != planned:
        fail("the destination, or a required mod's place, on main is another one now. Nothing was sent. Start a new run.")
    if changed:
        fail(f"the publishing code on main has changed since this run started ({', '.join(changed)}). "
             "Nothing was sent. Start a new run.")


def jar_name(version):
    if not VERSION_RE.fullmatch(version):
        fail(f"version must look like 0.8.0, got {version!r}")
    return f"{MOD_ID}-{version}.jar"


def check_release(release, version, directory):
    """Returns the release's jar bytes, after checking they are what GitHub published."""
    name = jar_name(version)
    if release.get("tag_name") != f"v{version}":
        fail(f"GitHub returned the release {release.get('tag_name')!r}, expected 'v{version}'")
    if release.get("draft") is not False:
        fail(f"the GitHub release v{version} is a draft, not a published release")
    if not isinstance(release.get("prerelease"), bool):
        fail("GitHub's record doesn't say whether this is a prerelease")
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
    others = {}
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
            if other not in OTHER_MODS:
                fail(f"the jar names {other}, which is not in distribution_mod.py")
            # The sites list one relation per mod for the whole jar, so its mods have to agree.
            entry = {"modId": other, "type": dependency.get("type"), "versionRange": dependency.get("versionRange")}
            if others.setdefault(other, entry) != entry:
                fail(f"the jar's mods disagree about {other}: {others[other]} and {entry}")
    return list(others.values())


def release_type(prerelease, version):
    """release, beta or alpha for a GitHub release.

    GitHub only knows prerelease or not. A prerelease is alpha when its version says so, else beta.
    """
    suffix = version.partition("-")[2]
    if not prerelease:
        if suffix:
            fail(f"v{version} has a prerelease version but GitHub marks it as a full release. "
                 "Correct the GitHub release first.")
        return "release"
    return "alpha" if suffix.lower().startswith("alpha") else "beta"


def release_notes(release, version):
    """The GitHub release's notes, without the `category:` line some start with for the modpack, and without the
    steps for installing from GitHub that some end with."""
    text = re.sub(r"\Acategory: .*\n", "", (release.get("body") or "").replace("\r\n", "\n"))
    notes = text.partition("\n## Installation\n")[0].strip()
    if not notes:
        fail(f"the GitHub release v{version} has no notes to use as the changelog")
    return notes


def asked(name, event, ref, repository):
    """What this run is about: {"commit": ...} or {"version": ...}, and whether it asks to send."""
    if ref != "refs/heads/main":
        fail(f"releases are only sent from main, not {ref}")
    if name == "workflow_run":
        run = event.get("workflow_run") or {}
        # A pull request, a fork or another branch can also run a workflow called "Release".
        wanted = {"event": "push", "head_branch": "main", "conclusion": "success"}
        wrong = [key for key, value in wanted.items() if run.get(key) != value]
        if (run.get("head_repository") or {}).get("full_name") != repository:
            wrong.append("head_repository")
        if (run.get("path") or "").split("@")[0] != RELEASE_WORKFLOW:
            wrong.append("path")
        if wrong:
            fail(f"the run that started this is not a finished release from main (wrong: {', '.join(wrong)})")
        return {"commit": run["head_sha"], "send": True}
    if name == "workflow_dispatch":
        inputs = event.get("inputs") or {}
        version = inputs.get("version") or ""
        if not VERSION_RE.fullmatch(version):
            fail(f"version must look like 0.8.0, got {version!r}")
        return {"version": version, "send": str(inputs.get("send")).lower() == "true"}
    fail(f"a {name} event can't send a release")


def tag_commit(tag):
    """The commit of a tag that is on main (the checked-out commit's history), or a stop."""
    found = subprocess.run(["git", "rev-parse", "--verify", "--quiet", f"refs/tags/{tag}^{{commit}}"],
                           capture_output=True, text=True)
    if found.returncode:
        fail(f"this repository has no tag {tag}")
    commit = found.stdout.strip()
    if subprocess.run(["git", "merge-base", "--is-ancestor", commit, "HEAD"], capture_output=True).returncode:
        fail(f"{tag} is not on main, so it can't be sent")
    return commit


def pick(request, releases, commit_of=tag_commit):
    """The version to handle, or None when the finished Release run made no release."""
    published = [r for r in releases if r.get("draft") is False]
    if "commit" in request:
        matches = [r for r in published if r.get("target_commitish") == request["commit"]]
        if not matches:
            return None
    else:
        matches = [r for r in published if r.get("tag_name") == f"v{request['version']}"]
    if len(matches) != 1:
        fail(f"expected one published GitHub release, found {len(matches)}")
    [release] = matches
    version = (release.get("tag_name") or "")[1:]
    if release.get("tag_name") != f"v{version}" or not VERSION_RE.fullmatch(version):
        fail(f"{release.get('tag_name')!r} is not a release version")
    commit = commit_of(f"v{version}")
    if "commit" in request and commit != request["commit"]:
        fail(f"v{version} points at {commit}, not at the commit the Release run built")
    jars = [a for a in release.get("assets", []) if a.get("name") == jar_name(version)]
    makers = {(who or {}).get("login") for who in [release.get("author"), *(a.get("uploader") for a in jars)]}
    if not jars or makers != {PUBLISHER}:
        fail(f"v{version} and its jar were not both published by this repository's release workflow")
    return version


def is_newest(version, releases):
    """True for the highest full release. A prerelease or an older version never counts."""
    full = [tuple(map(int, r["tag_name"][1:].split("."))) for r in releases
            if r.get("draft") is False and r.get("prerelease") is False
            and re.fullmatch(r"v\d+\.\d+\.\d+", r.get("tag_name") or "")]
    return "-" not in version and bool(full) and tuple(map(int, version.split("."))) == max(full)


def fetch_releases(environ, fetch=default_fetch):
    url = f"{environ.get('GITHUB_API_URL', 'https://api.github.com')}/repos/{environ['GITHUB_REPOSITORY']}/releases"
    releases = []
    for page in range(1, 100):
        request = Request(f"{url}?per_page=100&page={page}", headers={
            "Authorization": f"Bearer {environ['GH_TOKEN']}", "User-Agent": USER_AGENT})
        with fetch(request, timeout=30) as response:
            batch = json.load(response)
        releases += batch
        if len(batch) < 100:
            break
    return releases


def main(argv, environ=os.environ, fetch=default_fetch, commit_of=tag_commit):
    if len(argv) == 3 and argv[0] == "current" and argv[1] in SITE_SETTINGS:
        current(*argv[1:])
        print("Main still allows this: switched on, the same destination and the same publishing code.")
        return
    if len(argv) == 2 and argv[0] == "jar":
        print(jar_name(argv[1]))
        return
    if argv == ["newest"]:
        newest = is_newest(environ["VERSION"], fetch_releases(environ, fetch))
        print(f"v{environ['VERSION']} is {'' if newest else 'not '}the newest full release on GitHub.")
        write_env_file("GITHUB_OUTPUT", f"newest={str(newest).lower()}")
        return
    if argv != ["find"]:
        raise SystemExit(__doc__)
    event = json.loads(Path(environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    request = asked(environ["GITHUB_EVENT_NAME"], event, environ["GITHUB_REF"], environ["GITHUB_REPOSITORY"])
    releases = fetch_releases(environ, fetch)
    version = pick(request, releases, commit_of)
    if version is None:
        print("The Release run made no new release, so there is nothing to send.")
        write_env_file("GITHUB_OUTPUT", "version=\nsend=false")
        return
    print(f"This run is about v{version}.")
    write_env_file("GITHUB_OUTPUT", f"version={version}\nsend={str(request['send']).lower()}")


if __name__ == "__main__":
    main(sys.argv[1:])
