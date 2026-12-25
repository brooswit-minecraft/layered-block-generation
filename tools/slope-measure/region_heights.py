"""Reads walkable ground heights straight from a saved world's region files. Measurement only."""
import struct
import zlib

AIR = {"minecraft:air", "minecraft:cave_air", "minecraft:void_air"}
FLUID = {"minecraft:water", "minecraft:lava", "minecraft:bubble_column"}
SOFT = ("_sapling", "_flower", "tulip", "short_grass", "tall_grass", "fern", "dandelion", "poppy", "orchid",
        "allium", "azure_bluet", "oxeye", "cornflower", "lily_of", "lilac", "rose_bush", "peony", "sunflower",
        "dead_bush", "mushroom", "vine", "sugar_cane", "seagrass", "kelp", "lily_pad", "berry_bush", "roots",
        "sprouts", "torch", "pink_petals", "glow_lichen", "fire", "rail", "_carpet", "dripleaf", "bamboo", "cocoa",
        "pointed_dripstone", "candle", "button", "pressure_plate", "sign", "hanging", "spore_blossom")


class Reader:
    def __init__(self, data):
        self.d, self.p = data, 0

    def take(self, fmt, size):
        v = struct.unpack_from(fmt, self.d, self.p)[0]
        self.p += size
        return v

    def text(self):
        n = self.take('>H', 2)
        s = self.d[self.p:self.p + n].decode('utf-8', 'replace')
        self.p += n
        return s

    def value(self, t):
        if t == 1: return self.take('>b', 1)
        if t == 2: return self.take('>h', 2)
        if t == 3: return self.take('>i', 4)
        if t == 4: return self.take('>q', 8)
        if t == 5: return self.take('>f', 4)
        if t == 6: return self.take('>d', 8)
        if t == 7:
            n = self.take('>i', 4); self.p += n
            return self.d[self.p - n:self.p]
        if t == 8: return self.text()
        if t == 9:
            it = self.take('>b', 1); n = self.take('>i', 4)
            return [self.value(it) for _ in range(n)]
        if t == 10:
            out = {}
            while True:
                k = self.take('>b', 1)
                if k == 0: return out
                name = self.text(); out[name] = self.value(k)
        if t == 11:
            n = self.take('>i', 4); v = struct.unpack_from('>%di' % n, self.d, self.p); self.p += 4 * n
            return v
        if t == 12:
            n = self.take('>i', 4); v = struct.unpack_from('>%dQ' % n, self.d, self.p); self.p += 8 * n
            return v
        raise ValueError(t)


def chunk_nbt(region_dir, cx, cz, cache={}):
    path = region_dir / f"r.{cx >> 5}.{cz >> 5}.mca"
    if path not in cache:
        cache[path] = path.read_bytes() if path.exists() else b''
    data = cache[path]
    if len(data) < 8192: return None
    i = (cx & 31) + (cz & 31) * 32
    off = int.from_bytes(data[i * 4:i * 4 + 3], 'big') * 4096
    if off == 0: return None
    n = struct.unpack_from('>I', data, off)[0]
    r = Reader(zlib.decompress(data[off + 5:off + 4 + n]))
    r.take('>b', 1); r.text()
    return r.value(10)


def kind(entry):
    """(class, height in sixteenths): 0 air, 1 plant or other soft cover, 2 fluid, 3 tree, 4 ground."""
    name = entry['Name']; props = entry.get('Properties', {})
    if name in AIR: return 0, 0
    if name in FLUID: return 2, 0
    if name.endswith('_leaves') or name.endswith('_log') or name.endswith('_wood'): return 3, 16
    if name == 'minecraft:snow': return 4, 2 * int(props.get('layers', 1))
    if name.startswith('dynamicterrain:') and 'layers' in props:
        return 4, int(props['layers'])
    short = name.split(':', 1)[1]
    if any(s in short for s in SOFT) and not short.endswith('_block'): return 1, 0
    return 4, 16


def columns(region_dir, cx, cz, min_y=-64):
    """For each of the 256 columns (x fastest): (height in sixteenths above the world floor, cover class)."""
    nbt = chunk_nbt(region_dir, cx, cz)
    if nbt is None or 'full' not in nbt.get('Status', ''): return None
    sections = {}
    for s in nbt['sections']:
        bs = s.get('block_states')
        if not bs: continue
        pal = [kind(e) for e in bs['palette']]
        if 'data' not in bs:
            if pal[0][0] == 0: continue
            sections[s['Y']] = (pal, None, 0); continue
        bits = max(4, (len(pal) - 1).bit_length())
        sections[s['Y']] = (pal, bs['data'], bits)
    out = [None] * 256
    left = 256
    for sy in sorted(sections, reverse=True):
        pal, data, bits = sections[sy]
        per = 64 // bits if bits else 0; mask = (1 << bits) - 1
        for y in range(15, -1, -1):
            for i in range(256):
                st = out[i]
                if st is not None and len(st) == 2: continue
                idx = 0 if data is None else (data[(y * 256 + i) // per] >> (((y * 256 + i) % per) * bits)) & mask
                k, h = pal[idx]
                if k == 4 and h > 0:
                    cover = st[0] if st else 0
                    out[i] = (((sy * 16 + y) - min_y) * 16 + h, cover); left -= 1
                else:
                    out[i] = [k]  # the block right above whatever is found next
        if left == 0: break
    return [c if c is not None and len(c) == 2 else (0, 0) for c in out]


def names(region_dir, cx, cz, dx, dz, y0, y1):
    """Block names of one column, bottom up."""
    nbt = chunk_nbt(region_dir, cx, cz); out = []
    for y in range(y0, y1):
        s = next((s for s in nbt['sections'] if s['Y'] == y >> 4), None); bs = s['block_states']; pal = bs['palette']
        i = ((y & 15) * 256) + dz * 16 + dx
        if 'data' in bs:
            bits = max(4, (len(pal) - 1).bit_length()); per = 64 // bits
            e = pal[(bs['data'][i // per] >> ((i % per) * bits)) & ((1 << bits) - 1)]
        else: e = pal[0]
        p = e.get('Properties', {})
        out.append(f"{y}:{e['Name'].split(':')[1]}" + (f"[{p['layers']}]" if 'layers' in p else '') + (f"<{p['level']}>" if 'level' in p else ''))
    return ' '.join(out)
