# Nexus Mods release checklist

The page itself is made and changed by hand, on Nexus's website, by the account's owner. New versions can be
sent by `.github/workflows/nexus-publish.yml`, which uses Nexus's official [upload API][nexus-api]. It is off
(`nexus_publishing=disabled`) until the steps in [publishing-setup.md](publishing-setup.md) are done. Until
then, and whenever it isn't used, follow this list.

Rules last read on December 23, 2026. Read the two linked pages again before the first upload, because new
AI rules apply in full from January 2, 2027.

## Published so far

The page is [Layered Block Generation, mod 1626](https://www.nexusmods.com/minecraft/mods/1626). Add a row for each
later upload.

| Version | Nexus file | GitHub jar's SHA-256 | Checked |
| --- | --- | --- | --- |
| 0.6.0 | 5900 on the page, API File ID 8683440 | `90e8fd8b1216d96ce5736028c016fa8e292d49f3cfbbae92c924668922ec2834` | December 23, 2026: published by its owner with Layered Blocks as a requirement. **Not checked yet:** whether the download holds this same jar |

## Before the first page

- [ ] The release exists on GitHub and is the one to list.
- [ ] Verify Layered Blocks 0.11.0 or newer is listed on Nexus before uploading this release: [mod 1624](https://www.nexusmods.com/minecraft/mods/1624). The previous verified listing was 0.8.0.
- [ ] It is 0.6.0 or newer, so the `/smoothslopes debug` test commands aren't in it. See
      `docs/curseforge-publishing.md`.
- [ ] The account's owner has read Nexus's terms and [file submission guidelines][rules].
- [ ] Every claim in the description is true of this version. Nexus prohibits misleading descriptions.

## Get the exact file

- [ ] Download `smoothslopes-<version>.jar` from the GitHub release. Don't rebuild it.
- [ ] Check its sha256 against the one GitHub shows beside the file. For 0.6.0 it is
      `90e8fd8b1216d96ce5736028c016fa8e292d49f3cfbbae92c924668922ec2834`.
- [ ] If the upload form takes a `.jar`, upload that file as it is. If it wants an archive, put only the
      untouched jar in a `.zip`. Nexus recommends zip or 7z over rar, and refuses password-protected files.
      Nexus also refuses "additional archives inside the mod structure". If it quarantines the zip because of
      the jar, ask its support; don't repack the jar.

## Fill in the page

Paste the fields, requirements, summary and description from [nexus-listing.md](nexus-listing.md), which follows
the points below.

- [ ] Game: Minecraft. Name: Layered Block Generation. Version: the same as on GitHub.
- [ ] Near the top, say "Minecraft 1.21.1, NeoForge 21.1.250 or newer", and to install it on the server and every client.
- [ ] Required mods: Layered Blocks 0.11.0 or newer, as a Nexus requirement: mod 1624. Don't upload its
      jar here.
- [ ] Say that smoothing is on by default, only changes newly generated chunks, and is switched with
      `worldgenSmoothing` in `smoothslopes-server.toml`.
- [ ] Say that chunks made with the mod keep its Layered Blocks blocks, so Layered Blocks has to stay installed.
- [ ] Changelog: the GitHub release notes. License: MIT. Link the GitHub repository as the source.
- [ ] A full GitHub release goes under Main files. For a GitHub prerelease, put "alpha" or "beta" in the
      file's name and description, and don't replace the current main file with it.
- [ ] Permissions: Nexus's new "AI Training/Tool Usage" and "Forks/Parallel Versions" choices start at
      "Ask Me". Choose them on purpose and keep them consistent with the MIT license.
- [ ] Pictures are real screenshots of this version.

## Tag the AI use

Nexus requires disclosure and allows AI-made mods when the tag is right. Its [AI policy][ai] has three tags.

- [ ] **AI-Generated Content: yes.** Nexus uses it where "AI produced the majority of the code", which is
      the case for this mod.
- [ ] **AI Media: yes** if the page text or any picture was made with AI. Nexus counts "AI promotional art,
      thumbnails, videos, mod page descriptions". This repository's README was
      written with AI.
- [ ] **AI Assisted: no.** That tag is for "Developer-led code, content, or mod assets, with limited AI
      involvement" and asks for evidence of it.
- [ ] Say it in the description too, for example: "Most of this mod's code and this page's text were written
      with AI coding tools, directed and tested by the author." Change it if it isn't accurate.

## Publish and check

- [ ] The account's owner reads the whole page, then publishes it.
- [ ] After the virus scan, download the file from the page and compare the jar's sha256 again.
- [ ] Install that download and Layered Blocks on a clean NeoForge 1.21.1 server and client, and start both.
- [x] In a pull request, add the page's link to the README and its number to `nexus_mod_id` in
      `distribution.properties`.

## Each later release

The workflow sends the zip, name, description, category, changelog and required mods. It never archives the
previous file. By hand:

- [ ] Update the version, file and SHA-256 in [nexus-listing.md](nexus-listing.md).
- [ ] Repeat "Get the exact file" and "Publish and check".
- [ ] Upload the new version, move the previous main file to old files, and add the changelog.
- [ ] Check that the tags and requirements are still right.

[nexus-api]: https://www.nexusmods.com/news/15454
[rules]: https://help.nexusmods.com/article/28-file-submission-guidelines
[ai]: https://help.nexusmods.com/article/180-ai-policy-changes-2026
