# Nexus Mods listing: Layered Block Generation

Text for the [Nexus page, mod 1626](https://www.nexusmods.com/minecraft/mods/1626), which the account's owner
published by hand on December 23, 2026. Follow [nexus-release-checklist.md](nexus-release-checklist.md) for the
order, the terms, the AI tags and the checks. The live page may be worded differently.
New files can be sent there by a
workflow that is off, see [publishing-setup.md](publishing-setup.md). It never changes the page's text.

`scripts/test_nexus_listing.py` fails if the requirements below stop matching the mod's own metadata.

## Fields

| Field | Value |
| --- | --- |
| Game | Minecraft |
| Name | Layered Block Generation |
| Version | 0.6.0 |
| File | `smoothslopes-0.6.0.jar` from the [GitHub release](https://github.com/brooswit-minecraft/layered-block-generation/releases/tag/v0.6.0), untouched |
| File's SHA-256 | `90e8fd8b1216d96ce5736028c016fa8e292d49f3cfbbae92c924668922ec2834` |
| File type | Main file |
| Install on | The server and every client |
| License | MIT |
| Source | https://github.com/brooswit-minecraft/layered-block-generation |
| Tags | AI-Generated Content, and AI Media because this text was written with AI. Not AI Assisted |

The version, file and SHA-256 were the newest on December 23, 2026. For a later release, copy them from GitHub.

## Requirements

| Mod | Mod ID | Oldest version | Add it as |
| --- | --- | --- | --- |
| Layered Blocks | `layeredslopes` | 0.11.0 | Nexus requirement: https://www.nexusmods.com/minecraft/mods/1624 |

Layered Blocks 0.8.0 is on Nexus as mod 1624. Don't upload another mod's jar to this page.

## Summary

```text
Smooths the one-block steps of newly generated terrain and caves with thin layers, in every dimension. Needs Layered Blocks 0.11.0 or newer.
```

## Description

Nexus formats descriptions with BBCode.

```bbcode
New terrain comes out smoother: where the ground would step up or down by a whole block, this mod fills the step with thin layers from [url=https://www.nexusmods.com/minecraft/mods/1624]Layered Blocks[/url]. It works on the surface and on cave floors and ceilings, in every dimension.

[b]Requirements[/b]
[list]
[*]Minecraft 1.21.1 with NeoForge 21.1.250 or newer
[*][url=https://www.nexusmods.com/minecraft/mods/1624]Layered Blocks[/url] 0.11.0 or newer
[/list]
Install both on the server and on every client.

[b]Good to know[/b]
[list]
[*]Smoothing is on by default. To turn it off, set worldgenSmoothing = false in smoothslopes-server.toml.
[*]Only newly generated chunks change. Chunks you already have keep their steps, so you can see a border between old and new ground.
[*]Smoothed chunks are made of Layered Blocks' own blocks, so keep Layered Blocks installed in that world. Back up before you add either mod.
[/list]

[b]Source and license[/b]
MIT licensed. Source code, issues and original releases: [url=https://github.com/brooswit-minecraft/layered-block-generation]GitHub[/url]. The file here is the same jar as on GitHub.

[b]AI use[/b]
Most of this mod's code and this page's text were written with AI coding tools, directed and tested by the author.
```

The account's owner changes the AI sentence if it isn't accurate, and checks every other claim before publishing.
