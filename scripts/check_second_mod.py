"""CI-only check that another mod's own ground is smoothed, on a real NeoForge dedicated server.

src/secondMod is a separate mod that only knows Layered Blocks. It adds three kinds of ground:

* ash:  has a layered form and is in this mod's `smoothable` tag, so it must be smoothed;
* slag: has a layered form but is not in the tag, so it must stay as it was generated;
* dust: is in the tag, but its layered form is worth 15 layers, not a whole block, so it must stay too.

It also brings a world preset with three dimensions of exactly the same hills and caves: one of ash,
slag and dust, one of stone, and one of obsidian, which nothing smooths. The stone one shows what
smoothing does to this ground, the obsidian one what the ground was before. Block by block, read from
the saved world:

1. In a new world (its spawn chunks are made while the server is still starting), ash became what stone
   became, with the same layers in the same places (at the edges of chunks underground: about as many,
   see UNDERGROUND_TOLERANCE), and slag and dust are untouched.
2. A data pack that adds slag to the tag, taken in with /reload, makes new slag ground smooth like stone,
   and changes nothing that already existed.
3. After a restart all of that is still there, and new ground is smoothed the same way.

Usage: python3 scripts/check_second_mod.py <mod jar> --second-mod <jar> --layered-blocks <jar>
"""
import argparse
import gzip
import json
import struct
import tempfile
import time
import zlib
from collections import Counter
from pathlib import Path

import neoforge_server as neoforge

MIN_Y, MAX_Y = 32, 96  # what the second mod's noise settings fill
DIMENSIONS = {"mixed": ("minecraft:overworld", "region"),
              "stone": ("secondmod:stone", "dimensions/secondmod/stone/region"),
              "natural": ("secondmod:natural", "dimensions/secondmod/natural/region")}
AIR = "minecraft:air"
STONE, LAYERED_STONE = "minecraft:stone", "dynamicterrain:layered_stone"
OBSIDIAN = "minecraft:obsidian"
MATERIALS = ("ash", "slag", "dust")
COMPARED = 4  # chunks along each side of a compared area
LEAST = {"surface": 100, "cave floor": 25, "cave ceiling": 25}
# Underground, a chunk is smoothed by its own caves as they were generated, plus one block of each chunk
# beside it, and those may be finished already. So the outer columns of a chunk depend on which chunk was
# smoothed first, which is up to the server's timing, in stone just as in any other ground. They can't be
# compared layer by layer: there it only has to be about as much, and only of the right material. In all
# other columns this much may differ, for a wall or gap so thin that two sections of the chunk share it.
UNDERGROUND_TOLERANCE = 0.02
EDGE_SHARE = 0.5
SLAG_PACK = {
    "pack.mcmeta": {"pack": {"pack_format": 48, "description": "Lets slag be smoothed"}},
    "data/smoothslopes/tags/block/smoothable.json": {"values": ["secondmod:slag_block"]},
}


# --- Reading a saved world ---------------------------------------------------------------------

def read_nbt(data):
    """The root compound of uncompressed NBT, as plain Python values."""
    position = 0

    def take(form):
        nonlocal position
        values = struct.unpack_from(">" + form, data, position)
        position += struct.calcsize(">" + form)
        return values

    def text():
        nonlocal position
        length, = take("H")
        position += length
        return data[position - length:position].decode("utf-8", "replace")

    def value(kind):
        if kind in SCALARS:
            return take(SCALARS[kind])[0]
        if kind == 8:
            return text()
        if kind in ARRAYS:
            length, = take("i")
            return take(f"{length}{ARRAYS[kind]}")
        if kind == 9:
            element, length = take("bi")
            return [value(element) for _ in range(length)]
        if kind == 10:
            result = {}
            while True:
                element, = take("b")
                if element == 0:
                    return result
                name = text()
                result[name] = value(element)
        raise ValueError(f"Unknown NBT tag {kind}")

    kind, = take("b")
    text()
    return value(kind)


SCALARS = {1: "b", 2: "h", 3: "i", 4: "q", 5: "f", 6: "d"}
ARRAYS = {7: "b", 11: "i", 12: "q"}


def read_chunk(region_folder, chunk_x, chunk_z):
    """One chunk's NBT, or None if it was never saved."""
    path = Path(region_folder) / f"r.{chunk_x >> 5}.{chunk_z >> 5}.mca"
    if not path.exists():
        return None
    data = path.read_bytes()
    slot = 4 * ((chunk_x & 31) + 32 * (chunk_z & 31))
    if len(data) < 8192 or data[slot:slot + 4] == b"\0\0\0\0":
        return None
    start = int.from_bytes(data[slot:slot + 3], "big") * 4096
    length, compression = struct.unpack_from(">IB", data, start)
    body = data[start + 5:start + 4 + length]
    unpack = {1: gzip.decompress, 2: zlib.decompress, 3: bytes}
    if compression not in unpack:
        raise RuntimeError(f"Chunk {chunk_x},{chunk_z} uses unknown compression {compression}")
    return read_nbt(unpack[compression](body))


def state_name(state):
    properties = state.get("Properties", {})
    if not properties:
        return state["Name"]
    return state["Name"] + "[" + ",".join(f"{key}={properties[key]}" for key in sorted(properties)) + "]"


def section_blocks(section):
    """The 4096 blocks of a section in y, z, x order."""
    states = section["block_states"]
    palette = [state_name(state) for state in states["palette"]]
    if len(palette) == 1:
        return palette * 4096
    bits = max(4, (len(palette) - 1).bit_length())
    mask, each = (1 << bits) - 1, 64 // bits
    blocks = []
    for long in states["data"]:
        blocks.extend(palette[(long >> bits * place) & mask] for place in range(each))
    return blocks[:4096]


def read_area(region_folder, chunk_x, chunk_z, size=COMPARED):
    """{(x, z): blocks from MIN_Y up} for a square of chunks, or None while one isn't fully made."""
    columns = {}
    for cx in range(chunk_x, chunk_x + size):
        for cz in range(chunk_z, chunk_z + size):
            chunk = read_chunk(region_folder, cx, cz)
            if chunk is None or chunk["Status"] != "minecraft:full":
                return None
            sections = {section["Y"]: section_blocks(section) for section in chunk["sections"]
                        if "block_states" in section}
            for z in range(16):
                for x in range(16):
                    columns[cx * 16 + x, cz * 16 + z] = tuple(
                        sections[y >> 4][(y & 15) * 256 + z * 16 + x] for y in range(MIN_Y, MAX_Y))
    return columns


# --- Comparing the three dimensions ------------------------------------------------------------

def expected(stone_block, material):
    """The block this material should be where the stone dimension has stone_block."""
    name, bracket, properties = stone_block.partition("[")
    renamed = {STONE: f"secondmod:{material}_block", LAYERED_STONE: f"secondmod:layered_{material}", AIR: AIR}
    return renamed.get(name, "?" + name) + bracket + properties


def compare(area, smoothed):
    """(problems, counts) of one area, where the materials in smoothed should have been smoothed."""
    problems, counts = [], Counter()

    def problem(kind, x, z, height, got, wanted):
        counts[kind] += 1
        if counts[kind] <= 5:
            problems.append(f"{kind} at {x} {MIN_Y + height} {z}: {got}, expected {wanted}")

    for (x, z), mixed in area["mixed"].items():
        stone, natural = area["stone"][x, z], area["natural"][x, z]
        material = next((name for name in MATERIALS if mixed[0] == f"secondmod:{name}_block"), None)
        if material is None or natural[0] != OBSIDIAN or set(natural) - {OBSIDIAN, AIR}:
            problem("unexpected ground", x, z, 0, mixed[0], "ash, slag or dust over natural ground")
            continue
        counts[f"{material} columns"] += 1
        top = max(height for height, block in enumerate(natural) if block == OBSIDIAN)
        # With so thin a roof, a cave right under it can decide what happens on top.
        thick = natural[top - 2:top + 1] == (OBSIDIAN,) * 3
        for height, before in enumerate(natural):
            was = STONE if before == OBSIDIAN else AIR
            like_stone, got = stone[height], mixed[height]
            changed = like_stone != was
            if material not in smoothed:
                counts[f"{material} stone would have changed"] += changed
                if got != expected(was, material):
                    problem(f"{material} did not stay as generated", x, z, height, got, expected(was, material))
                continue
            wanted = expected(like_stone, material)
            if changed and got == wanted:
                place = "surface" if height >= top else "cave ceiling" if "anchor=ceiling" in got else "cave floor"
                counts[f"{material} {place}"] += 1
                if "layers=" in got:
                    counts[f"{material} layers"] += int(got.partition("layers=")[2].partition(",")[0].rstrip("]"))
            if height < top or not thick:
                where = "chunk edge" if {x & 15, z & 15} & {0, 15} else "inside chunk"
                counts[f"{material} underground changes, {where}"] += changed
                counts[f"{material} underground changed too, {where}"] += got != expected(was, material)
                counts[f"{material} underground differences, {where}"] += got != wanted
                if got.partition("[")[0] not in (AIR, f"secondmod:{material}_block", f"secondmod:layered_{material}"):
                    problem(f"{material} has another block underground", x, z, height, got, wanted)
            elif got != wanted:
                problem(f"{material} surface differs from stone", x, z, height, got, wanted)

    for material in MATERIALS:
        if material in smoothed:
            for place, least in LEAST.items():
                if counts[f"{material} {place}"] < least:
                    problems.append(f"only {counts[f'{material} {place}']} smoothed blocks of {material}: {place}")
            stone_changed, changed_too, differ = (
                {where: counts[f"{material} underground {what}, {where}"] for where in ("inside chunk", "chunk edge")}
                for what in ("changes", "changed too", "differences"))
            if differ["inside chunk"] > UNDERGROUND_TOLERANCE * stone_changed["inside chunk"]:
                problems.append(f"{material} differs from stone underground in {differ['inside chunk']}"
                                f" blocks, where stone changed in {stone_changed['inside chunk']}")
            if changed_too["chunk edge"] < EDGE_SHARE * stone_changed["chunk edge"]:
                problems.append(f"{material} was hardly smoothed underground at chunk edges: {changed_too['chunk edge']}"
                                f" blocks, where stone changed in {stone_changed['chunk edge']}")
        elif counts[f"{material} stone would have changed"] < LEAST["surface"]:
            problems.append(f"too little {material} where smoothing would have done something")
    return problems, counts


def changes(before, after):
    """How many blocks differ between two readings of one area, over its three dimensions."""
    return sum(old != new for name in before for column, blocks in before[name].items()
               for old, new in zip(blocks, after[name][column], strict=True))


# --- Running it on a server --------------------------------------------------------------------

class World:
    def __init__(self, root):
        self.folder = Path(root) / "world"

    def load(self, server, chunk_x, chunk_z):
        """Loads the area, with one chunk more on each side, in all three dimensions, and keeps it loaded."""
        low = [16 * (chunk - 1) for chunk in (chunk_x, chunk_z)]
        high = [16 * (chunk + COMPARED + 1) - 1 for chunk in (chunk_x, chunk_z)]
        for dimension, _ in DIMENSIONS.values():
            server.run(f"execute in {dimension} run forceload add {low[0]} {low[1]} {high[0]} {high[1]}",
                       r"[Mm]arked \d+ chunks", 180)

    def read(self, server, chunk_x, chunk_z):
        server.run("save-all flush", r"Saved the game", 120)
        try:
            area = {name: read_area(self.folder / folder, chunk_x, chunk_z)
                    for name, (_, folder) in DIMENSIONS.items()}
        except (struct.error, zlib.error):
            return None  # the running server was writing this file just then
        return None if None in area.values() else area

    def settle(self, server, what, chunk_x, chunk_z, smoothed, seconds=420):
        """The area once it has stopped changing and is as it should be."""
        started, before = time.monotonic(), None
        while True:
            area = self.read(server, chunk_x, chunk_z)
            still = area is not None and area == before
            problems, counts = compare(area, smoothed) if area else (["not all chunks are made yet"], Counter())
            if still and not problems:
                print(f"Verified after {time.monotonic() - started:.0f} s: {what}", flush=True)
                for name in sorted(counts):
                    print(f"  {name}: {counts[name]}", flush=True)
                return area
            if time.monotonic() - started > seconds:
                raise RuntimeError(f"Not within {seconds} seconds: {what} (still changing: {not still})\n"
                                   + "\n".join(problems) + f"\n{dict(counts)}")
            before = area
            time.sleep(8)


def expect_unchanged(what, before, after):
    differences = changes(before, after)
    if differences:
        raise RuntimeError(f"{differences} blocks changed: {what}")
    print(f"Verified: no block changed: {what}", flush=True)


def add_slag_pack(world):
    for name, content in SLAG_PACK.items():
        path = world.folder / "datapacks" / "slag" / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(content))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mod")
    parser.add_argument("--second-mod", required=True)
    parser.add_argument("--layered-blocks", required=True)
    args = parser.parse_args()

    # Each is the lowest chunk of an area. The first is around spawn, the others are far from it.
    spawn, reloaded, restarted = (-2, -2), (200, 200), (400, 400)
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as directory:
        root = Path(directory)
        neoforge.install(root, neoforge.neo_version(Path(__file__).resolve().parent.parent),
                         {"level-seed": "1", "level-type": "secondmod:ground", "generate-structures": "false",
                          "online-mode": "false", "max-tick-time": "-1"})
        neoforge.set_mods(root, args.mod, args.layered_blocks, args.second_mod)
        world = World(root)

        with neoforge.Server(root) as server:
            world.load(server, *spawn)
            first = world.settle(server, "new world: ash is smoothed like stone, slag and dust are not", *spawn, {"ash"})

            slag_x, slag_z = next(column for column, blocks in first["mixed"].items() if blocks[0] == "secondmod:slag_block")
            tagged = f"if block {slag_x} {MIN_Y} {slag_z} #smoothslopes:smoothable"
            if server.test(tagged):
                raise RuntimeError("slag is in the tag before the data pack was added")
            add_slag_pack(world)
            server.send("reload")
            deadline = time.monotonic() + 120
            while not server.test(tagged):
                if time.monotonic() > deadline:
                    raise RuntimeError("The data pack was not taken in by /reload")
                time.sleep(2)
            world.load(server, *reloaded)
            second = world.settle(server, "after /reload with slag in the tag: new slag is smoothed too, dust is not",
                                  *reloaded, {"ash", "slag"})
            expect_unchanged("ground from before the reload", first, world.read(server, *spawn))

        with neoforge.Server(root) as server:
            world.load(server, *restarted)
            world.settle(server, "after a restart: new ground is smoothed the same way", *restarted, {"ash", "slag"})
            expect_unchanged("ground around spawn, after a restart", first, world.read(server, *spawn))
            expect_unchanged("ground made after the reload, after a restart", second, world.read(server, *reloaded))


if __name__ == "__main__":
    main()
