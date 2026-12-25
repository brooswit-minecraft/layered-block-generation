import contextlib
import io
import struct
import tempfile
import unittest
import zlib
from pathlib import Path

import check_second_mod as check

ROOT = Path(__file__).resolve().parent.parent
HEIGHT = check.MAX_Y - check.MIN_Y
OBSIDIAN, AIR, STONE = check.OBSIDIAN, check.AIR, check.STONE


def tag(kind, name, body):
    return bytes([kind]) + struct.pack(">H", len(name)) + name.encode() + body


def text(value):
    return struct.pack(">H", len(value)) + value.encode()


def compound(*tags):
    return b"".join(tags) + b"\0"


def section(y, blocks):
    """A saved section, written the way the game does: indexes packed into longs, none split over two."""
    palette = list(dict.fromkeys(blocks))
    states = []
    for block in palette:
        name, _, properties = block.rstrip("]").partition("[")
        pairs = [pair.split("=") for pair in properties.split(",") if pair]
        states.append(compound(tag(8, "Name", text(name)), *(
            [tag(10, "Properties", compound(*(tag(8, key, text(value)) for key, value in pairs)))] if pairs else [])))
    tags = [tag(9, "palette", struct.pack(">bi", 10, len(states)) + b"".join(states))]
    if len(palette) > 1:
        bits = max(4, (len(palette) - 1).bit_length())
        each = 64 // bits
        longs = [sum(palette.index(block) << bits * place for place, block in enumerate(blocks[start:start + each]))
                 for start in range(0, 4096, each)]
        tags.append(tag(12, "data", struct.pack(f">i{len(longs)}Q", len(longs), *longs)))
    return compound(tag(1, "Y", struct.pack(">b", y)), tag(10, "block_states", compound(*tags)))


def save_chunk(folder, chunk_x, chunk_z, block_at, status="minecraft:full"):
    sections = [section(y, [block_at(x, y * 16 + dy, z) for dy in range(16) for z in range(16) for x in range(16)])
                for y in range(check.MIN_Y >> 4, check.MAX_Y >> 4)]
    sections.append(compound(tag(1, "Y", struct.pack(">b", 7))))  # light only, as above the highest section
    body = zlib.compress(tag(10, "", compound(
        tag(8, "Status", text(status)), tag(5, "a float", struct.pack(">f", 1.5)),
        tag(11, "ints", struct.pack(">i3i", 3, 1, 2, 3)),
        tag(9, "sections", struct.pack(">bi", 10, len(sections)) + b"".join(sections)))))
    path = Path(folder) / f"r.{chunk_x >> 5}.{chunk_z >> 5}.mca"
    data = bytearray(path.read_bytes() if path.exists() else bytes(8192))
    start = len(data)
    data += struct.pack(">IB", len(body) + 1, 2) + body
    data += bytes(-len(data) % 4096)
    slot = 4 * ((chunk_x & 31) + 32 * (chunk_z & 31))
    data[slot:slot + 4] = (start // 4096).to_bytes(3, "big") + bytes([(len(data) - start) // 4096])
    path.write_bytes(data)


class TestReading(unittest.TestCase):
    def test_every_block_comes_back_where_it_was(self):
        def block_at(x, y, z):
            return AIR if y > 60 else f"m:layered[anchor=floor,layers={(x + 3 * y + 7 * z) % 31}]" if x % 2 else STONE
        with tempfile.TemporaryDirectory() as folder:
            for cx in (-1, 0):
                for cz in (-1, 0):
                    save_chunk(folder, cx, cz, block_at)
            area = check.read_area(folder, -1, -1, 2)
            self.assertEqual(len(list(Path(folder).iterdir())), 4)
        self.assertEqual(len(area), 32 * 32)
        for (x, z), blocks in area.items():
            self.assertEqual(blocks, tuple(block_at(x & 15, y, z & 15) for y in range(check.MIN_Y, check.MAX_Y)))

    def test_missing_and_unfinished_chunks_are_not_an_area(self):
        with tempfile.TemporaryDirectory() as folder:
            self.assertIsNone(check.read_area(folder, 0, 0, 1))
            save_chunk(folder, 0, 0, lambda x, y, z: STONE, "minecraft:noise")
            self.assertIsNone(check.read_area(folder, 0, 0, 1))
            self.assertIsNone(check.read_area(folder, 1, 0, 1))


GROUND = (OBSIDIAN,) * 10 + (AIR,) * 5 + (OBSIDIAN,) * 15 + (AIR,) * (HEIGHT - 30)


def put(blocks, height, block):
    return blocks[:height] + (block,) + blocks[height + 1:]


def layered(layers, anchor):
    return f"{check.LAYERED_STONE}[anchor={anchor},layers={layers}]"


def ground():
    """Three stripes, all smoothed the same in stone: on top, on the cave's floor and at its ceiling."""
    area = {"mixed": {}, "stone": {}, "natural": {}}
    stone = tuple(STONE if block == OBSIDIAN else block for block in GROUND)
    for height, block in ((30, layered(5, "floor")), (9, layered(12, "floor")), (14, layered(3, "ceiling"))):
        stone = put(stone, height, block)
    natural_stone = tuple(STONE if block == OBSIDIAN else block for block in GROUND)
    for x in range(30):
        material = check.MATERIALS[x // 10]
        for z in range(12):
            area["natural"][x, z] = GROUND
            area["stone"][x, z] = stone
            area["mixed"][x, z] = tuple(check.expected(block, material)
                                        for block in (stone if material == "ash" else natural_stone))
    return area


class TestComparing(unittest.TestCase):
    def test_right_ground_passes_and_is_counted(self):
        problems, counts = check.compare(ground(), {"ash"})
        self.assertEqual(problems, [])
        for place in ("surface", "cave floor", "cave ceiling"):
            self.assertEqual(counts[f"ash {place}"], 120)
        self.assertEqual(counts["ash layers"], 120 * (5 + 12 + 3))
        self.assertEqual(counts["slag stone would have changed"], 360)

    def wrong(self, x, height, block, smoothed=("ash",)):
        area = ground()
        area["mixed"][x, 0] = put(area["mixed"][x, 0], height, block)
        return check.compare(area, set(smoothed))[0]

    def test_other_layers_on_top_fail(self):
        self.assertIn("ash surface differs from stone at 0 62 0", self.wrong(0, 30, "secondmod:layered_ash[anchor=floor,layers=6]")[0])
        self.assertTrue(self.wrong(0, 30, AIR))
        self.assertTrue(self.wrong(0, 30, layered(5, "floor")))  # stone's own layers in ash ground

    def test_any_change_to_slag_or_dust_fails(self):
        self.assertIn("slag did not stay", self.wrong(10, 30, "secondmod:layered_slag[anchor=floor,layers=5]")[0])
        self.assertIn("dust did not stay", self.wrong(20, 14, "secondmod:layered_dust[anchor=ceiling,layers=3]")[0])
        self.assertIn("dust did not stay", self.wrong(20, 29, AIR)[0])

    def test_unsmoothed_slag_fails_once_it_is_tagged(self):
        problems, _ = check.compare(ground(), {"ash", "slag"})
        self.assertTrue(any("slag surface differs" in problem for problem in problems))
        self.assertTrue(any("slag differs from stone underground" in problem for problem in problems))

    def test_only_a_few_underground_differences_pass(self):
        area = ground()
        for wrong, x in enumerate((1, 2, 3, 4, 5, 6)):
            area["mixed"][x, 1] = put(area["mixed"][x, 1], 9, "secondmod:ash_block")
            self.assertEqual(bool(check.compare(area, {"ash"})[0]), wrong + 1 > 0.02 * 2 * 9 * 11)

    def test_other_layers_underground_pass_only_at_the_edge_of_a_chunk(self):
        for x, fails in ((0, False), (1, True)):
            area = ground()
            for z in range(1, 12):
                area["mixed"][x, z] = put(area["mixed"][x, z], 9, "secondmod:layered_ash[anchor=floor,layers=11]")
            self.assertEqual(any("differs from stone underground" in problem
                                 for problem in check.compare(area, {"ash"})[0]), fails)

    def test_stone_in_ash_ground_fails_on_chunk_edges_too(self):
        self.assertIn("another block underground", self.wrong(0, 9, layered(12, "floor"))[0])

    def test_ground_that_smoothing_never_reached_fails(self):
        area = ground()
        area["stone"] = {column: tuple(STONE if block == OBSIDIAN else block for block in GROUND) for column in area["stone"]}
        area["mixed"] = {column: tuple(check.expected(block, check.MATERIALS[column[0] // 10]) for block in blocks)
                         for column, blocks in area["stone"].items()}
        problems, _ = check.compare(area, {"ash"})
        self.assertEqual(len(problems), 5)

    def test_changes_counts_blocks_in_every_dimension(self):
        area, other = ground(), ground()
        self.assertEqual(check.changes(area, other), 0)
        other["mixed"][0, 0] = put(other["mixed"][0, 0], 3, AIR)
        other["stone"][5, 5] = put(other["stone"][5, 5], 3, AIR)
        self.assertEqual(check.changes(area, other), 2)


class TestChunkEdges(unittest.TestCase):
    COLUMNS = 10 + 12 - 1  # of ash on a chunk's edge: x = 0 or z = 0

    def edges(self, change=lambda x, z, blocks: blocks):
        area = ground()
        ash = check.columns_of(area, "ash")
        area["mixed"].update({column: change(*column, area["mixed"][column]) for column in ash})
        return check.edges(area["natural"], area["stone"], area["mixed"], ash)

    def problems(self, change, most_different=0.9):
        return check.edge_problems("ash", self.edges(change), most_different)

    def test_counts_only_edges_and_only_underground(self):
        self.assertEqual(self.edges(), {
            "one blocks": 2 * self.COLUMNS, "other blocks": 2 * self.COLUMNS, "different": 0,
            "one layers": (16 - 12 + 3) * self.COLUMNS, "other layers": (16 - 12 + 3) * self.COLUMNS})
        inside = self.edges(lambda x, z, blocks: put(blocks, 9, AIR) if x and z else put(blocks, 30, AIR))
        self.assertEqual(inside["different"], 0)

    def test_the_same_and_slightly_moved_layers_pass(self):
        self.assertEqual(self.problems(lambda x, z, blocks: blocks, 0.0), [])
        moved = [11, 13]  # as much up as down
        self.assertEqual(self.problems(lambda x, z, blocks: put(
            blocks, 9, f"secondmod:layered_ash[anchor=floor,layers={moved[(x + z) % 2]}]")), [])

    def test_too_little_and_too_much_smoothing_fail(self):
        little = self.problems(lambda x, z, blocks: put(blocks, 9, "secondmod:ash_block"))
        self.assertEqual(len(little), 2)
        much = self.problems(lambda x, z, blocks: put(blocks, 12, "secondmod:layered_ash[anchor=floor,layers=2]"))
        self.assertEqual(len(much), 2)
        deep = self.problems(lambda x, z, blocks: put(blocks, 9, "secondmod:layered_ash[anchor=floor,layers=6]"))
        self.assertEqual(len(deep), 1)  # as many blocks, but far more of each

    def test_more_differences_than_stone_shows_itself_fail(self):
        def change(x, z, blocks):
            return put(blocks, 9, f"secondmod:layered_ash[anchor=floor,layers={11 if (x + z) % 2 else 13}]")
        self.assertIn("more than stone differs from itself (0.0%", self.problems(change, 0.0)[0])
        self.assertIn("more than stone differs from itself", self.problems(change, 0.4)[0])
        self.assertEqual(self.problems(change, 0.5), [])

    def test_whole_check_on_right_and_wrong_ground(self):
        def world(stone=False, ash=False, columns=lambda x, z: x == 0 or z == 0):
            area = ground()
            for x, z in filter(lambda column: columns(*column), area["stone"]):
                layers = 11 if (x + z) % 2 else 13  # as much up as down
                if stone:
                    area["stone"][x, z] = put(area["stone"][x, z], 9, layered(layers, "floor"))
                if ash and x < 10:
                    area["mixed"][x, z] = put(area["mixed"][x, z], 9, f"secondmod:layered_ash[anchor=floor,layers={layers}]")
            return area

        def run(first, swapped, backwards):
            with contextlib.redirect_stdout(io.StringIO()) as out:
                check.check_edges({"backwards": backwards, check.SWAPPED: swapped}, first, {})
            return out.getvalue()

        self.assertIn("Stone came out the same in every order", run(ground(), ground(), ground()))
        with self.assertRaisesRegex(RuntimeError, "more than stone differs from itself"):
            run(world(ash=True), ground(), ground())
        # Ash may do in the overworld what stone does in the overworld.
        self.assertNotIn("same in every order", run(world(ash=True), world(stone=True), ground()))
        # But not something that stone does in no world of the same order.
        with self.assertRaisesRegex(RuntimeError, "both outside the overworld, ash: .* more than stone differs from itself"):
            run(ground(), world(ash=True), world(stone=True, columns=lambda x, z: x == 0))
        with self.assertRaisesRegex(RuntimeError, "stone differs inside chunks"):
            run(ground(), ground(), world(stone=True, columns=lambda x, z: True))
        other = ground()
        other["natural"][3, 3] = put(other["natural"][3, 3], 0, AIR)
        with self.assertRaisesRegex(RuntimeError, "same ground"):
            run(ground(), ground(), other)


class TestSecondModData(unittest.TestCase):
    def test_the_three_dimensions_have_one_shape(self):
        folder = ROOT / "src/secondMod/resources/data/secondmod/worldgen/noise_settings"
        shapes = []
        for name in ("mixed", "stone", "natural"):
            settings = check.json.loads((folder / f"{name}.json").read_text())
            shapes.append((settings["noise"], settings["noise_router"], settings["sea_level"]))
        self.assertEqual(shapes[0], shapes[1])
        self.assertEqual(shapes[0], shapes[2])
        self.assertEqual((shapes[0][0]["min_y"], shapes[0][0]["height"]), (check.MIN_Y, HEIGHT))

    def test_in_the_second_preset_only_stone_and_ash_change_places(self):
        folder = ROOT / "src/secondMod/resources/data/secondmod/worldgen/world_preset"
        ground, swapped = (check.json.loads((folder / f"{name}.json").read_text())["dimensions"]
                           for name in ("ground", "stone_in_overworld"))
        overworld, stone = swapped["minecraft:overworld"], swapped["secondmod:stone"]
        swapped["minecraft:overworld"], swapped["secondmod:stone"] = stone, overworld
        self.assertEqual(swapped, ground)
        self.assertEqual(overworld["generator"]["settings"], "secondmod:stone")


if __name__ == "__main__":
    unittest.main()
