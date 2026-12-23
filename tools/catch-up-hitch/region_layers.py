#!/usr/bin/env python3
"""Disposable CI only: counts layered blocks per chunk in saved region files.

Reads the .mca files of a world directly (no server, no RCON): for each requested chunk it decodes
the chunk NBT, walks every section's block palette and packed data, and counts blocks whose id
starts with `dynamicterrain:layered_`, split into three height bands (below Y=-64, Y=-64..159 and
Y>=160) plus the lowest and highest Y that holds one.

Used by hitch_probe.py; also runnable on its own:
    region_layers.py <region-dir> <chunk-x0> <chunk-z0> <size>
"""
import io
import struct
import sys
import zlib
import gzip
from pathlib import Path

LAYERED_PREFIX = "dynamicterrain:layered_"
DEEP_BELOW = -64
HIGH_FROM = 160


class _Reader:
    def __init__(self, data):
        self.buf = io.BytesIO(data)

    def read(self, n):
        out = self.buf.read(n)
        if len(out) != n:
            raise EOFError("truncated NBT")
        return out

    def byte(self):
        return struct.unpack('>b', self.read(1))[0]

    def short(self):
        return struct.unpack('>h', self.read(2))[0]

    def int(self):
        return struct.unpack('>i', self.read(4))[0]

    def string(self):
        n = struct.unpack('>H', self.read(2))[0]
        return self.read(n).decode('utf-8', errors='replace')


def _payload(r, tag):
    if tag == 1:
        return r.byte()
    if tag == 2:
        return r.short()
    if tag == 3:
        return r.int()
    if tag == 4:
        return struct.unpack('>q', r.read(8))[0]
    if tag == 5:
        return struct.unpack('>f', r.read(4))[0]
    if tag == 6:
        return struct.unpack('>d', r.read(8))[0]
    if tag == 7:
        return r.read(r.int())
    if tag == 8:
        return r.string()
    if tag == 9:
        inner = r.byte()
        n = r.int()
        return [_payload(r, inner) for _ in range(n)]
    if tag == 10:
        out = {}
        while True:
            t = r.byte()
            if t == 0:
                return out
            name = r.string()
            out[name] = _payload(r, t)
    if tag == 11:
        n = r.int()
        return list(struct.unpack(f'>{n}i', r.read(4 * n)))
    if tag == 12:
        n = r.int()
        return list(struct.unpack(f'>{n}q', r.read(8 * n)))
    raise ValueError(f"unknown NBT tag {tag}")


def parse_nbt(data):
    r = _Reader(data)
    tag = r.byte()
    r.string()
    return _payload(r, tag)


def read_chunk(region_path, cx, cz):
    """The chunk's root compound, or None if the region file has no saved copy of it."""
    if not region_path.exists():
        return None
    with open(region_path, 'rb') as handle:
        header = handle.read(4096)
        if len(header) < 4096:
            return None
        index = 4 * ((cx & 31) + (cz & 31) * 32)
        offset = int.from_bytes(header[index:index + 3], 'big')
        if offset == 0:
            return None
        handle.seek(offset * 4096)
        length = struct.unpack('>i', handle.read(4))[0]
        compression = handle.read(1)[0]
        body = handle.read(length - 1)
    if compression == 2:
        raw = zlib.decompress(body)
    elif compression == 1:
        raw = gzip.decompress(body)
    elif compression == 3:
        raw = body
    else:
        raise ValueError(f"unsupported chunk compression {compression} in {region_path.name}")
    return parse_nbt(raw)


def _indices(data, bits, count=4096):
    per_long = 64 // bits
    mask = (1 << bits) - 1
    out = []
    for value in data:
        value &= (1 << 64) - 1
        for _ in range(per_long):
            out.append(value & mask)
            value >>= bits
            if len(out) == count:
                return out
    return out


def chunk_layers(root):
    """{'total', 'deep', 'mid', 'high', 'min_y', 'max_y', 'status'} for one chunk root."""
    result = {"total": 0, "deep": 0, "mid": 0, "high": 0, "min_y": None, "max_y": None,
              "status": root.get("Status", "?")}
    for section in root.get("sections", []):
        states = section.get("block_states")
        if not states:
            continue
        palette = [entry.get("Name", "") for entry in states.get("palette", [])]
        layered = {i for i, name in enumerate(palette) if name.startswith(LAYERED_PREFIX)}
        if not layered:
            continue
        base_y = section["Y"] * 16
        if len(palette) == 1:
            ys = [(base_y + dy, 256) for dy in range(16)]
        else:
            bits = max(4, (len(palette) - 1).bit_length())
            per_y = [0] * 16
            for position, index in enumerate(_indices(states.get("data", []), bits)):
                if index in layered:
                    per_y[position >> 8] += 1
            ys = [(base_y + dy, n) for dy, n in enumerate(per_y) if n]
        for y, n in ys:
            result["total"] += n
            band = "deep" if y < DEEP_BELOW else "high" if y >= HIGH_FROM else "mid"
            result[band] += n
            result["min_y"] = y if result["min_y"] is None else min(result["min_y"], y)
            result["max_y"] = y if result["max_y"] is None else max(result["max_y"], y)
    return result


def area_layers(region_dir, cx0, cz0, size):
    """{(cx, cz): chunk_layers or None} for the size x size chunks starting at (cx0, cz0)."""
    out = {}
    for cx in range(cx0, cx0 + size):
        for cz in range(cz0, cz0 + size):
            region = Path(region_dir) / f"r.{cx >> 5}.{cz >> 5}.mca"
            try:
                root = read_chunk(region, cx, cz)
            except (EOFError, ValueError, zlib.error, OSError):
                root = None
            out[(cx, cz)] = None if root is None else chunk_layers(root)
    return out


if __name__ == '__main__':
    region_dir, x0, z0, size = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4])
    for (cx, cz), layers in sorted(area_layers(region_dir, x0, z0, size).items()):
        print(cx, cz, layers)
