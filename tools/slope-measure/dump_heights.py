#!/usr/bin/env python3
"""Measurement only. Boots a real server, generates fixed areas, prints every column's height to the log."""
import base64, re, struct, sys, time, zlib
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent)); sys.path.insert(0, str(Path(__file__).parents[1] / 'freeterraforged-acceptance'))
import ftf_acceptance as ftf
import region_heights

SITES = [(40, -240)]  # chunk positions, 12 x 12 chunks each
SIZE = 12


# The first forceload on heavy land takes longer than the acceptance script's ten seconds.
_connect = ftf.socket.create_connection
ftf.socket.create_connection = lambda address, timeout=None: _connect(address, timeout=300)


def settled(cmd, log, limit):
    """Runs the server's ticks as fast as they go until the surface work stops shrinking."""
    print(cmd("tick query")[0].replace('\n', ' '), flush=True)
    cmd("tick sprint 200000")
    start = time.time(); last = None; same = 0
    while time.time() - start < limit and same < 4:
        time.sleep(10)
        stats = [l[l.index('SLOPESTAT'):].strip() for l in log.read_text(errors='replace').splitlines() if 'SLOPESTAT' in l]
        now = stats[-1].split(' surfaces=')[1].split()[0] if stats else None
        same = same + 1 if now == last else 0; last = now
    cmd("tick sprint stop")
    print('\n'.join(stats[::max(1, len(stats) // 60)]), flush=True); print('LAST', stats[-1], flush=True)


def main():
    repo = Path(sys.argv[1]).resolve(); land = sys.argv[2]; smoothing = sys.argv[3] == 'on'; settle = int(sys.argv[4])
    level = f"slopes-{land}"; game = repo / 'run'
    if land == 'ftf': del SITES[4:]
    ftf.SEED = 0 if land == 'vanilla' else ftf.SEED
    ftf.write_server_properties(game, 25580, 25590, level, smoothing)
    with open(game / 'server.properties', 'a') as f: f.write('max-tick-time=-1\n')
    if land == 'vanilla':  # plain game: leave FreeTerraForged off the classpath
        real = ftf.subprocess.Popen
        ftf.subprocess.Popen = lambda args, **kw: real(['runServer' if a == 'runFtfAcceptanceServer' else a for a in args], **kw)
    if land == 'ftf':
        ftf.seed_datapack(game, level, Path(sys.argv[5]).resolve())
    process, log = ftf.run_server(repo, Path(f'{level}.log').resolve())
    cmd = lambda *c: ftf.rcon('127.0.0.1', 25590, ftf.RCON_PASSWORD, *c)
    try:
        restart = len(sys.argv) > 6 and sys.argv[6] == 'restart'
        if restart: print(cmd("tick freeze")[0], flush=True)
        for cx, cz in SITES:  # small patches, so that the game ticks in between, as it does around a player
            for a in range(0, SIZE, 4):
                for b in range(0, SIZE, 4):
                    cmd(f"forceload add {(cx+a)*16} {(cz+b)*16} {(cx+a+3)*16} {(cz+b+3)*16}")
            print('loaded', cx, cz, flush=True)
        if restart:
            print(cmd("tick step 30")[0], flush=True)
            time.sleep(8)
            print('BEFORE STOP', cmd("time query gametime")[0], flush=True)
            ftf.stop_server(process, log, 25590)
            time.sleep(3)
            process, log = ftf.run_server(repo, Path(f'{level}.log').resolve())
            print('AFTER STOP', cmd("time query gametime")[0], cmd("forceload query")[0][:200], flush=True)
        if smoothing:
            settled(cmd, Path(f'{level}.log'), settle)
        else:
            for _ in range(settle // 20):
                time.sleep(20); print(cmd("tick query")[0].replace('\n', ' '), flush=True)
        print(cmd("save-all flush")[0], flush=True)
        time.sleep(5)
    finally:
        ftf.stop_server(process, log, 25590)
    region = game / level / 'region'
    print('REGIONBYTES', sum(f.stat().st_size for f in region.glob('*.mca')))
    print('MODWRITES', [l.strip() for l in Path(f'{level}.log').read_text(errors='replace').splitlines() if 'MODWRITE' in l])
    for x in range(102, 105):
        for z in range(106, 109):
            print('NAMES', x, z, region_heights.names(region, 40 + x // 16, -240 + z // 16, x % 16, z % 16, 44, 52))
    for n, (cx, cz) in enumerate(SITES):
        heights = [[0] * (SIZE * 16) for _ in range(SIZE * 16)]; cover = [bytearray(SIZE * 16) for _ in range(SIZE * 16)]
        missing = 0
        for a in range(SIZE):
            for b in range(SIZE):
                cols = region_heights.columns(region, cx + a, cz + b)
                if cols is None: missing += 1; continue
                for i, (h, c) in enumerate(cols):
                    heights[a * 16 + i % 16][b * 16 + i // 16] = h; cover[a * 16 + i % 16][b * 16 + i // 16] = c
        wet = [(x, z, heights[x][z]) for x in range(SIZE * 16) for z in range(SIZE * 16) if cover[x][z] == 2]
        layered = [w for w in wet if w[2] % 16]
        print(f"WET {land} {n} columns={len(wet)} layered={len(layered)} {layered[:40]}")
        flat = [h for row in heights for h in row]
        delta = [flat[0]] + [flat[i] - flat[i - 1] for i in range(1, len(flat))]
        raw = struct.pack('<%di' % len(delta), *delta)
        raw = b''.join(raw[k::4] for k in range(4)) + b''.join(bytes(c) for c in cover)
        text = base64.b85encode(zlib.compress(raw, 9)).decode()
        print(f"SITE {land} {n} missing={missing} parts={(len(text) + 3999) // 4000}")
        for i in range(0, len(text), 4000):
            print(f"DATA {land} {n} {i // 4000} {text[i:i + 4000]}")


if __name__ == '__main__':
    main()
