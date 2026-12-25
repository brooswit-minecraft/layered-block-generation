# Publishing Layered Block Generation to CurseForge

The GitHub release is the original. `.github/workflows/curseforge-publish.yml` can send that same jar
to CurseForge through CurseForge's [official upload API][api]. It is off: `distribution.properties` says
`curseforge_publishing=disabled`, and there is no CurseForge project for this mod yet.

The accounts, environment and switch are described in [publishing-setup.md](publishing-setup.md).

## Layered Blocks comes first

Layered Block Generation requires it, so nothing can be sent until Layered Blocks has its own approved CurseForge
project with a file of version 0.11.0 or newer.

## Commands

The released mod has no commands of its own. The test commands `/smoothslopes debug hold`, `release` and `status`
are in a separate test-only mod in `build/fixtures`, which no release step uploads. CI starts a real server with
the built jar and checks both. Releases up to 0.5.1 still have the commands, so list a later one.

## What each run does

| Run | What happens |
| --- | --- |
| A Release run finished on `main` and made a release | Checks it. If publishing is enabled, checks again and uploads once. |
| A Release run that made no release | Nothing. |
| By hand, `send` off (default) | Checks the GitHub release and prints what would be sent. Doesn't contact CurseForge. |
| By hand, `send` on | The same as after a release. Fails while publishing is disabled. |
| By hand, `found` set | Records what a person saw on CurseForge. Sends nothing. |

Checks before anything can be sent:

- The release and its jar were published by GitHub's own release bot, from a tag on `main`.
- The jar is the GitHub release asset, and its sha256 is the one GitHub recorded when it was published.
  If a release also carries a `.sha512` file, that must match too.
- The jar's own `neoforge.mods.toml` says `smoothslopes`, the same version, Minecraft `[1.21.1]` and
  NeoForge.
- Project, jar, metadata and publishing code are the ones the run checked first, and `main` still has publishing
  enabled for that project at the moment of sending.

What CurseForge is told:

- **Game versions:** 1.21.1, NeoForge, Client and Server. The run first checks that CurseForge knows each name.
- **Release type:** a full GitHub release is `release`. A GitHub prerelease is `alpha` when its version
  says alpha, otherwise `beta`.
- **Relations:** taken from the jar's required, optional and incompatible mods. Today that is one, Layered Blocks 0.11.0 or newer.
  Until its project is in `distribution.properties`, a check run says so and publishing can't be
  enabled. The API has no field for a relation's lowest version, so the listing's text has to give it.
- **Changelog:** the GitHub release notes.
- **Manual release:** off, so a file becomes public once CurseForge's moderators approve it.

A run counts as sent only when CurseForge answers with a file ID. If the answer is lost or unclear, the run
fails, says it doesn't know, and that version is blocked until a person has looked.

## What the API can't do

CurseForge's article describes no way to list a project's files, to name the project behind an ID, or to
read back the hash of an uploaded file. Instead, this repository keeps its own record: each upload is a GitHub
deployment of the release's tag, on the repository's Deployments page. A version recorded as sent is never
sent again. It can't know about a file someone uploaded by hand until that is recorded: run the workflow with
that version and `found` set to `sent`.

A person still has to check on CurseForge:

1. the project ID, before it is written into `distribution.properties`;
2. that no version uploaded there by hand is still unrecorded, before publishing is turned on;
3. after the first upload, that the file downloaded from CurseForge has the same sha256.

## The project page

The account's owner creates the project by hand. `README.md` can be the starting text. The project needs a
picture of at least 400 by 400 pixels.

[api]: https://support.curseforge.com/support/solutions/articles/9000197321-curseforge-api
