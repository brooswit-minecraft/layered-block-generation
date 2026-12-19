#!/usr/bin/env python3
"""Disposable CI only: assembles the exact player pack listed in pack.json into a mods folder.

GitHub-released mods come from `gh release download` at the exact tag. Modrinth mods are matched
by exact version number for this loader and Minecraft version, and each file is checked against
the sha512 Modrinth publishes for it. Required Modrinth dependencies the pack does not list are
added (newest compatible) and named in the manifest, since the server cannot boot without them.
Writes pack-manifest.json with every file, its source and its sha512.

Usage: fetch_pack.py <pack.json> <mods-dir>
"""
import hashlib
import json
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

API = "https://api.modrinth.com/v2"
USER_AGENT = "brooswit-minecraft/layered-slopes-smooth-terrain exact-pack-route CI"
SKIP_SUFFIXES = ("-sources.jar", "-javadoc.jar", "-dev.jar", "-api.jar", "-slim.jar")


def get_json(path, **params):
    query = "?" + urllib.parse.urlencode({k: json.dumps(v) if isinstance(v, list) else v
                                         for k, v in params.items()}) if params else ""
    request = urllib.request.Request(API + path + query, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.load(response)


def sha512(path):
    digest = hashlib.sha512()
    with open(path, "rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def github_mod(entry, mods_dir):
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run(["gh", "release", "download", entry["tag"], "-R", entry["repo"], "-p", "*.jar", "-D", tmp],
                       check=True)
        jars = sorted(p for p in Path(tmp).glob("*.jar") if not p.name.endswith(SKIP_SUFFIXES))
        if len(jars) != 1:
            raise RuntimeError(f"{entry['name']} {entry['tag']}: expected one mod jar, found "
                               f"{[p.name for p in Path(tmp).glob('*.jar')]}")
        target = mods_dir / jars[0].name
        target.write_bytes(jars[0].read_bytes())
    return {"name": entry["name"], "source": f"github:{entry['repo']}@{entry['tag']}", "file": target.name,
            "sha512": sha512(target)}


def modrinth_versions(project, minecraft):
    return get_json(f"/project/{project}/version", loaders=["neoforge"], game_versions=[minecraft])


def download_primary(version, mods_dir):
    files = version["files"]
    file = next((f for f in files if f.get("primary")), files[0])
    target = mods_dir / file["filename"]
    request = urllib.request.Request(file["url"], headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=120) as response:
        target.write_bytes(response.read())
    actual = sha512(target)
    if actual != file["hashes"]["sha512"]:
        raise RuntimeError(f"{file['filename']}: sha512 {actual} does not match Modrinth's {file['hashes']['sha512']}")
    return target, actual


def modrinth_mod(entry, minecraft, mods_dir):
    try:
        versions = modrinth_versions(entry["project"], minecraft)
    except urllib.error.HTTPError as error:
        hits = get_json("/search", query=entry["name"], facets=[["categories:neoforge"], [f"versions:{minecraft}"]])
        raise RuntimeError(f"{entry['name']}: Modrinth project '{entry['project']}' not found ({error}). "
                           f"Search hits: {[(h['slug'], h['title']) for h in hits.get('hits', [])[:8]]}")
    # Modrinth version numbers often carry a build suffix ("2.0.5+mc1.21.1", "1.0.8-neoforge-1.21"):
    # the pack's number matches itself or itself plus a "+..." or "-..." suffix, and must name
    # exactly one version.
    wanted = entry["version"]
    match = [v for v in versions
             if v["version_number"] == wanted or v["version_number"].startswith((wanted + "+", wanted + "-"))]
    if len(match) > 1:
        raise RuntimeError(f"{entry['name']}: '{wanted}' matches several versions: "
                           f"{[v['version_number'] for v in match]}")
    if not match:
        raise RuntimeError(f"{entry['name']}: no NeoForge {minecraft} version '{entry['version']}' on Modrinth "
                           f"project '{entry['project']}'. Available: {[v['version_number'] for v in versions[:15]]}")
    version = match[0]
    target, digest = download_primary(version, mods_dir)
    record = {"name": entry["name"], "source": f"modrinth:{entry['project']}@{version['version_number']}",
              "file": target.name, "sha512": digest}
    return record, version


def main():
    pack = json.loads(Path(sys.argv[1]).read_text())
    mods_dir = Path(sys.argv[2])
    mods_dir.mkdir(parents=True, exist_ok=True)
    minecraft = pack["minecraft"]
    manifest = {"minecraft": minecraft, "neoforge": pack["neoforge"], "mods": [], "added_dependencies": []}
    for entry in pack["github"]:
        manifest["mods"].append(github_mod(entry, mods_dir))
    included = set()
    pending_deps = []
    for entry in pack["modrinth"]:
        record, version = modrinth_mod(entry, minecraft, mods_dir)
        manifest["mods"].append(record)
        included.add(version["project_id"])
        pending_deps.extend(version.get("dependencies", []))
    while pending_deps:
        dep = pending_deps.pop(0)
        if dep.get("dependency_type") != "required" or not dep.get("project_id") or dep["project_id"] in included:
            continue
        included.add(dep["project_id"])
        if dep.get("version_id"):
            version = get_json(f"/version/{dep['version_id']}")
        else:
            versions = modrinth_versions(dep["project_id"], minecraft)
            if not versions:
                raise RuntimeError(f"required dependency {dep['project_id']} has no NeoForge {minecraft} version")
            version = versions[0]
        target, digest = download_primary(version, mods_dir)
        manifest["added_dependencies"].append({"source": f"modrinth:{dep['project_id']}@{version['version_number']}",
                                               "file": target.name, "sha512": digest})
        pending_deps.extend(version.get("dependencies", []))
    Path("pack-manifest.json").write_text(json.dumps(manifest, indent=2))
    for record in manifest["mods"] + manifest["added_dependencies"]:
        print(f"pack: {record['file']}  {record['source']}  sha512={record['sha512'][:16]}...", flush=True)


if __name__ == "__main__":
    main()
