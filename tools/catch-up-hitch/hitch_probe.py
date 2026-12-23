#!/usr/bin/env python3
"""Disposable CI only: a matched fresh-world measurement of the 36-chunk catch-up hitch.

Each arm boots the exact pack (installed by the workflow) in a brand-new world with the same seed
and the same FreeTerraForged preset datapack, then runs the same bounded workload:

  1. Settle: 30 s idle after startup.
  2. Load phase (profiled): four fresh 6x6 = 36-chunk batches, each made FULL at once with the
     vanilla `forceload add` command (the same burst a player arriving in new terrain causes),
     45 s apart, then 60 s more. A JFR recording (`settings=profile`) and Minecraft's own `/jfr`
     cover exactly this phase. The server's "Can't keep up" warnings and `/tick query` (polled
     every 5 s, i.e. each 100-tick window) are recorded per batch.
  3. Visibility phase (not profiled): two more fresh 36-chunk batches, one at a time. Every 5 s
     for 150 s the world is saved (`save-all`, no flush) and the batch's chunks are read straight
     from the region files, so each chunk's first layered block and its final count are timed
     from what is really saved, not from mod counters.
  4. Settle 60 s, `save-all flush`, then count layered blocks in all six batches by height band
     (below Y=-64, Y=-64..159, Y>=160), so a fix can be checked for dropped deep or high
     transitions against the same areas.

Arms are given as label:jar:smoothing (smoothing = on|off); each arm swaps only the Layered Block
Generation jar in mods/ and the worldgenSmoothing switch. Nothing is a pass/fail threshold: it
fails only if a server does not start or a smoothing arm writes no layered block at all.

Usage: hitch_probe.py <server-dir> <datapack-dir> --arm label:jar:on [--arm ...] [--out prefix]
"""
import argparse
import importlib.util
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location(
    "ftf_acceptance", HERE.parent / "freeterraforged-acceptance" / "ftf_acceptance.py")
ftf = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ftf)
sys.path.insert(0, str(HERE))
from region_layers import area_layers  # noqa: E402

BATCH = 6  # chunks per side: 36 chunks per batch
# Chunk origins, each well inside one region file and far from spawn and from each other, so every
# batch is fresh terrain that no earlier batch or spawn generated.
LOAD_BATCHES = [(200, 8), (8, 200), (-216, 8), (8, -216)]
VISIBILITY_BATCHES = [(200, 200), (-216, -216), (200, -216)]
LOAD_GAP_S = 45
LOAD_TAIL_S = 60
VISIBILITY_WINDOW_S = 150
# HITCH_FOCUS=late: skip the load phase, run only the first two visibility batches with a longer
# window, and poll /smoothslopes debug status, to trace the coastal chunks whose first layers
# arrive ~135 s after FULL.
FOCUS_LATE = os.environ.get("HITCH_FOCUS") == "late"
if FOCUS_LATE:
    VISIBILITY_BATCHES = VISIBILITY_BATCHES[:2]
    VISIBILITY_WINDOW_S = 260
POLL_S = 5
CANT_KEEP_UP = re.compile(r"\[(\d\d):(\d\d):(\d\d)\].*Can't keep up!.*Running (\d+)ms or (\d+) ticks behind")


def rcon(port, *commands, timeout=120):
    """RCON with a long socket timeout: a command can sit behind a main-thread stall for many
    seconds (the stall being measured), which the acceptance helper's 10 s timeout treats as fatal."""
    import socket
    original = socket.create_connection
    socket.create_connection = lambda address, *a, **k: original(address, timeout)
    try:
        return ftf.rcon('127.0.0.1', port, ftf.RCON_PASSWORD, *commands)
    finally:
        socket.create_connection = original


def server_java_pid(server_dir):
    """The dedicated server's own java process (run.sh starts it as a child)."""
    best = None
    for entry in Path('/proc').iterdir():
        if not entry.name.isdigit():
            continue
        try:
            cmd = (entry / 'cmdline').read_bytes().replace(b'\0', b' ').decode(errors='replace')
            cwd = os.readlink(entry / 'cwd')
        except OSError:
            continue
        if 'java' in cmd and Path(cwd).resolve() == server_dir.resolve():
            pid = int(entry.name)
            best = pid if best is None else max(best, pid)
    if best is None:
        raise RuntimeError("could not find the server's java process")
    return best


def run_pack_server(server_dir, log_path, ready_deadline=600):
    log = open(log_path, 'w')
    process = subprocess.Popen(['bash', 'run.sh', 'nogui'], cwd=server_dir, stdout=log,
                               stderr=subprocess.STDOUT, start_new_session=True)
    deadline = time.monotonic() + ready_deadline
    while time.monotonic() < deadline:
        text = Path(log_path).read_text(errors='replace')
        if re.search(r'Done \(', text):
            return process, log
        if re.search(r'Failed to start the minecraft server|ModLoadingException|'
                     r'Missing or unsupported mandatory dependencies', text):
            raise RuntimeError(f"server failed to start, see {log_path}:\n{text[-4000:]}")
        if process.poll() is not None:
            raise RuntimeError(f"server exited before readiness, see {log_path}:\n{text[-4000:]}")
        time.sleep(2)
    raise RuntimeError(f"server startup timeout, see {log_path}")


def forceload(port, origin, add=True):
    cx, cz = origin
    x0, z0 = cx * 16, cz * 16
    x1, z1 = x0 + BATCH * 16 - 1, z0 + BATCH * 16 - 1
    return rcon(port, f"forceload {'add' if add else 'remove'} {x0} {z0} {x1} {z1}")[0]


def tick_query(port):
    reply = rcon(port, "tick query")[0]
    out = {}
    for key, pattern in (("avg", r"Average time per tick: ([\d.]+)"), ("p50", r"P50: ([\d.]+)"),
                         ("p95", r"P95: ([\d.]+)"), ("p99", r"P99: ([\d.]+)")):
        match = re.search(pattern, reply)
        if match:
            out[key] = float(match.group(1))
    return out


def behind_warnings(log_path):
    """Every "Can't keep up" warning as (seconds since midnight, ms behind)."""
    out = []
    for line in Path(log_path).read_text(errors='replace').splitlines():
        match = CANT_KEEP_UP.search(line)
        if match:
            h, m, s, ms, _ = (int(g) for g in match.groups())
            out.append((h * 3600 + m * 60 + s, ms))
    return out


def clock_s():
    t = time.localtime()
    return t.tm_hour * 3600 + t.tm_min * 60 + t.tm_sec


def pct(values, p):
    if not values:
        return None
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, max(0, round(p / 100 * len(ordered) + 0.5) - 1))]


def load_phase(port, server_dir, label, log_path, workdir):
    pid = server_java_pid(server_dir)
    jfr_path = workdir / f"hitch-{label}.jfr"
    subprocess.run(['jcmd', str(pid), 'JFR.start', 'name=hitch', 'settings=profile',
                    f'filename={jfr_path}'], check=True, capture_output=True)
    mc_jfr = rcon(port, "jfr start")[0]
    print(f"probe[{label}] load phase: JFR on pid {pid}; /jfr start: {mc_jfr.strip()[:120]}", flush=True)
    windows = []
    polls = []
    stalls = []
    for number, origin in enumerate(LOAD_BATCHES, start=1):
        start_clock, start, sent_wall = clock_s(), time.monotonic(), time.time()
        reply = forceload(port, origin)
        stalls.append((sent_wall, time.time()))
        print(f"probe[{label}] batch {number} at chunk {origin}: {reply.strip()[:100]} "
              f"(command returned after {time.monotonic() - start:.2f} s)", flush=True)
        span = LOAD_GAP_S if number < len(LOAD_BATCHES) else LOAD_GAP_S + LOAD_TAIL_S
        while time.monotonic() - start < span:
            time.sleep(POLL_S)
            q = tick_query(port)
            q["batch"] = number
            q["t"] = round(time.monotonic() - start, 1)
            polls.append(q)
        windows.append((number, start_clock, clock_s()))
    mc_stop = rcon(port, "jfr stop")[0]
    subprocess.run(['jcmd', str(pid), 'JFR.stop', 'name=hitch'], check=True, capture_output=True)
    for origin in LOAD_BATCHES:
        forceload(port, origin, add=False)
    warnings = behind_warnings(log_path)
    per_batch = []
    for number, t0, t1 in windows:
        hits = [ms for (t, ms) in warnings if t0 <= t <= t1 + 1]
        batch_polls = [p for p in polls if p["batch"] == number]
        per_batch.append({
            "batch": number,
            "behind_warnings": len(hits),
            "behind_ms_total": sum(hits),
            "behind_ms_max": max(hits) if hits else 0,
            "tick_p95_max_ms": max((p.get("p95", 0) for p in batch_polls), default=None),
            "tick_p99_max_ms": max((p.get("p99", 0) for p in batch_polls), default=None),
            "tick_avg_mean_ms": round(statistics.mean(p.get("avg", 0) for p in batch_polls), 2) if batch_polls else None,
        })
    print(f"probe[{label}] /jfr stop: {mc_stop.strip()[:160]}", flush=True)
    for number, t0, t1 in windows:
        for (t, ms) in warnings:
            if t0 <= t <= t1 + 1:
                print(f"probe[{label}] batch {number}: Can't keep up {ms} ms behind, {t - t0} s after the batch was added",
                      flush=True)
    for q in polls:
        print(f"probe[{label}] tick query batch {q['batch']} t={q['t']}s avg {q.get('avg')} p50 {q.get('p50')} "
              f"p95 {q.get('p95')} p99 {q.get('p99')}", flush=True)
    return {"jfr": str(jfr_path), "per_batch": per_batch, "polls": polls, "stalls": stalls}


def visibility_phase(port, server_dir, level_name, label):
    region_dir = server_dir / level_name / 'region'
    batches = []
    for number, origin in enumerate(VISIBILITY_BATCHES, start=1):
        start = time.monotonic()
        forceload(port, origin)
        first_layer = {}
        first_full = {}
        last_change = {}
        last_count = {}
        tick_p99 = []
        while time.monotonic() - start < VISIBILITY_WINDOW_S:
            time.sleep(POLL_S)
            rcon(port, "save-all")
            time.sleep(1)
            t = round(time.monotonic() - start, 1)
            if FOCUS_LATE:
                status = rcon(port, "smoothslopes debug status")[0].strip().replace("\n", " | ")
                print(f"probe[{label}] visibility batch {number} t={t}s status: {status[:600]}", flush=True)
                ticks = tick_query(port)
                if "p99" in ticks:
                    tick_p99.append(ticks["p99"])
                print(f"probe[{label}] visibility batch {number} t={t}s tick {ticks}", flush=True)
            for pos, layers in area_layers(region_dir, origin[0], origin[1], BATCH).items():
                count = layers["total"] if layers else 0
                if layers and layers["status"].endswith("full") and pos not in first_full:
                    first_full[pos] = t
                if count and pos not in first_layer:
                    first_layer[pos] = t
                if count != last_count.get(pos, 0):
                    last_change[pos] = t
                    last_count[pos] = count
        forceload(port, origin, add=False)
        chunks = BATCH * BATCH
        firsts = sorted(first_layer.values())
        stables = sorted(last_change[p] for p in first_layer)
        # From the first save that shows the chunk FULL to its first and last layered change: the
        # mod's own share of the delay, separate from generation. Same 5 s save cadence, so +-5 s.
        full_to_first = sorted(first_layer[p] - first_full[p] for p in first_layer if p in first_full)
        full_to_last = sorted(last_change[p] - first_full[p] for p in first_layer if p in first_full)
        fulls = sorted(first_full.values())
        batch = {
            "batch": number, "origin": origin, "chunks": chunks,
            "tick_p99_max_ms": max(tick_p99) if tick_p99 else None,
            "tick_p99_p50_ms": pct(sorted(tick_p99), 50) if tick_p99 else None,
            "chunks_with_layers": len(firsts),
            "first_layer_p50_s": pct(firsts, 50), "first_layer_p95_s": pct(firsts, 95),
            "first_layer_max_s": firsts[-1] if firsts else None,
            "last_change_p50_s": pct(stables, 50), "last_change_p95_s": pct(stables, 95),
            "last_change_max_s": stables[-1] if stables else None,
            "chunks_full": len(fulls), "full_p50_s": pct(fulls, 50), "full_p95_s": pct(fulls, 95),
            "full_to_first_p50_s": pct(full_to_first, 50), "full_to_first_p95_s": pct(full_to_first, 95),
            "full_to_last_p50_s": pct(full_to_last, 50), "full_to_last_p95_s": pct(full_to_last, 95),
            "per_chunk": {f"{x},{z}": [first_full.get((x, z)), first_layer.get((x, z)), last_change.get((x, z)),
                                       last_count.get((x, z), 0)]
                          for (x, z) in sorted(set(last_count) | set(first_layer) | set(first_full))},
        }
        batches.append(batch)
        for key, (full_t, first_t, last_t, count) in batch["per_chunk"].items():
            if first_t is not None and (full_t is None or first_t - full_t > 30):
                print(f"probe[{label}] visibility batch {number} late chunk {key}: FULL {full_t} s, first layer "
                      f"{first_t} s, last change {last_t} s, {count} layered blocks", flush=True)
        print(f"probe[{label}] visibility batch {number}: {batch['chunks_with_layers']}/{chunks} chunks with layers; "
              f"first layer p50/p95/max {batch['first_layer_p50_s']}/{batch['first_layer_p95_s']}/"
              f"{batch['first_layer_max_s']} s; last change p50/p95/max {batch['last_change_p50_s']}/"
              f"{batch['last_change_p95_s']}/{batch['last_change_max_s']} s; FULL in saves {batch['chunks_full']}/36 "
              f"p50/p95 {batch['full_p50_s']}/{batch['full_p95_s']} s; FULL->first layer p50/p95 "
              f"{batch['full_to_first_p50_s']}/{batch['full_to_first_p95_s']} s; FULL->last change p50/p95 "
              f"{batch['full_to_last_p50_s']}/{batch['full_to_last_p95_s']} s; tick p99 p50/max "
              f"{batch['tick_p99_p50_ms']}/{batch['tick_p99_max_ms']} ms", flush=True)
    return batches


def coverage(server_dir, level_name):
    region_dir = server_dir / level_name / 'region'
    totals = {"total": 0, "deep": 0, "mid": 0, "high": 0, "min_y": None, "max_y": None,
              "chunks_saved": 0, "chunks_with_layers": 0}
    per_batch = []
    for origin in LOAD_BATCHES + VISIBILITY_BATCHES:
        b = {"origin": origin, "total": 0, "deep": 0, "high": 0}
        for cpos, layers in sorted(area_layers(region_dir, origin[0], origin[1], BATCH).items()):
            if layers is None:
                continue
            if FOCUS_LATE:
                print(f"chunkcount {cpos[0]},{cpos[1]} {layers['total']} {layers['min_y']} {layers['max_y']} "
                      f"{layers['status']}", flush=True)
            totals["chunks_saved"] += 1
            if layers["total"]:
                totals["chunks_with_layers"] += 1
            for key in ("total", "deep", "mid", "high"):
                totals[key] += layers[key]
            for key in ("total", "deep", "high"):
                b[key] += layers[key]
            if layers["min_y"] is not None:
                totals["min_y"] = layers["min_y"] if totals["min_y"] is None else min(totals["min_y"], layers["min_y"])
                totals["max_y"] = layers["max_y"] if totals["max_y"] is None else max(totals["max_y"], layers["max_y"])
        per_batch.append(b)
    totals["per_batch"] = per_batch
    return totals


def hot_frames(jfr_path, label, workdir):
    """Server-thread CPU samples from the JFR recording: top self frames, and inclusive shares for
    the frames that matter here (this mod, Sable, FreeTerraForged, chunk loading/lighting)."""
    summary = subprocess.run(['jfr', 'summary', str(jfr_path)], capture_output=True, text=True)
    lines = [l for l in (summary.stdout + summary.stderr).splitlines()
             if re.search(r"ExecutionSample|Duration|Start|Size|rror|GarbageCollection |ThreadPark ", l)]
    print(f"probe[{label}] jfr summary of {jfr_path.name} (exists={jfr_path.exists()}):\n" + "\n".join(lines[:20]),
          flush=True)
    printed = subprocess.run(['jfr', 'print', '--json', '--stack-depth', '96', '--events', 'jdk.ExecutionSample',
                              str(jfr_path)], capture_output=True, text=True)
    if printed.returncode != 0:
        print(f"probe[{label}] jfr print failed: {printed.stderr[:800]}", flush=True)
        return {"samples": 0}
    all_events = json.loads(printed.stdout)["recording"]["events"]
    threads = {}
    for event in all_events:
        name = ((event["values"].get("sampledThread") or {}).get("javaName")) or "?"
        threads[name] = threads.get(name, 0) + 1
    print(f"probe[{label}] samples by thread (top 12): "
          f"{sorted(threads.items(), key=lambda kv: -kv[1])[:12]}", flush=True)
    events = [e for e in all_events
              if ((e["values"].get("sampledThread") or {}).get("javaName")) == "Server thread"]
    self_counts, inclusive = {}, {}
    total = 0
    for event in events:
        frames = event["values"].get("stackTrace", {}) or {}
        frames = frames.get("frames", [])
        if not frames:
            continue
        total += 1
        names = []
        for frame in frames:
            method = frame["method"]
            names.append(f"{method['type']['name']}.{method['name']}")
        self_counts[names[0]] = self_counts.get(names[0], 0) + 1
        for name in set(names):
            inclusive[name] = inclusive.get(name, 0) + 1
    def share(n):
        return round(100.0 * n / total, 1) if total else 0.0
    top_self = sorted(self_counts.items(), key=lambda kv: -kv[1])[:25]
    interesting = [kv for kv in inclusive.items()
                   if re.search(r"smoothslopes|sable|freeterraforged|flowing|dynamicatmosphere|layeredslopes|"
                                r"ServerChunkCache|ChunkMap\.|LevelLightEngine|ServerLevel\.tick|"
                                r"MinecraftServer\.tickChildren|MinecraftServer\.tickServer", kv[0], re.I)]
    top_inclusive = sorted(interesting, key=lambda kv: -kv[1])[:40]
    print(f"probe[{label}] server-thread samples: {total}", flush=True)
    for name, n in top_inclusive:
        print(f"probe[{label}] inclusive {share(n):5.1f}% {n:6d} {name}", flush=True)
    for name, n in top_self:
        print(f"probe[{label}] self      {share(n):5.1f}% {n:6d} {name}", flush=True)
    gc = subprocess.run(['jfr', 'view', '--width', '160', 'gc-pauses', str(jfr_path)],
                        capture_output=True, text=True).stdout
    print(f"probe[{label}] gc pauses:\n{gc.strip()[:1500]}", flush=True)
    return {"samples": total,
            "top_inclusive": [[name, n, share(n)] for name, n in top_inclusive],
            "top_self": [[name, n, share(n)] for name, n in top_self]}


STALL_SKIP = re.compile(r"^(java[./]|jdk[./]|sun[./]|net[./]minecraft[./]util[./]thread[./]BlockableEventLoop\.|"
                        r"net[./]minecraft[./]server[./]level[./]ServerChunkCache\$MainThreadExecutor\.)")


def _jfr_time(value):
    """JFR JSON timestamp -> epoch seconds."""
    import datetime
    text = str(value).replace('Z', '+00:00')
    match = re.match(r"(.*T\d\d:\d\d:\d\d)(\.\d+)?(.*)", text)
    if not match:
        return None
    frac = (match.group(2) or '.0')[:7]
    return datetime.datetime.fromisoformat(match.group(1) + frac + (match.group(3) or '+00:00')).timestamp()


def _jfr_duration(value):
    """JFR JSON duration ("PT0.0123S", "PT1M2.5S" or nanoseconds) -> seconds."""
    if isinstance(value, (int, float)):
        return value / 1e9
    match = re.match(r"PT(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?", str(value))
    if not match:
        return 0.0
    h, m, sec = match.groups()
    return int(h or 0) * 3600 + int(m or 0) * 60 + float(sec or 0)


def stall_frames(jfr_path, label, stalls):
    """The server thread during each catch-up stall only (forceload sent -> its RCON reply): CPU
    samples by inclusive frame, and time spent parked or waiting by the first non-JDK caller, since
    a thread waiting on a worker never shows up as a CPU sample."""
    if not stalls:
        return {}
    lo, hi = min(a for a, _ in stalls) - 1, max(b for _, b in stalls) + 1
    def in_stall(t):
        return t is not None and any(a - 0.5 <= t <= b + 0.5 for a, b in stalls)
    printed = subprocess.run(['jfr', 'print', '--json', '--stack-depth', '96', '--events',
                              'jdk.ExecutionSample,jdk.ThreadPark,jdk.JavaMonitorWait,jdk.JavaMonitorEnter',
                              str(jfr_path)], capture_output=True, text=True)
    if printed.returncode != 0:
        print(f"probe[{label}] stall jfr print failed: {printed.stderr[:800]}", flush=True)
        return {}
    events = json.loads(printed.stdout)["recording"]["events"]
    stall_seconds = sum(b - a for a, b in stalls)
    cpu_total, cpu_incl, waits, wait_chains, wait_total = 0, {}, {}, {}, 0.0
    for event in events:
        values = event["values"]
        thread = (values.get("sampledThread") or values.get("eventThread") or {}).get("javaName")
        if thread != "Server thread":
            continue
        start = _jfr_time(values.get("startTime"))
        if not in_stall(start):
            continue
        frames = ((values.get("stackTrace") or {}).get("frames")) or []
        names = [f"{f['method']['type']['name']}.{f['method']['name']}" for f in frames]
        if event["type"] == "jdk.ExecutionSample":
            cpu_total += 1
            for name in set(names):
                if re.search(r"smoothslopes|sable|freeterraforged|terraforged|flowing|dynamicatmosphere|"
                             r"ServerChunkCache|ChunkMap\.|ChunkStatus|LevelLightEngine|ForceLoad|"
                             r"Commands\.|tickServer|tickChildren|ServerLevel\.tick|managedBlock", name, re.I):
                    cpu_incl[name] = cpu_incl.get(name, 0) + 1
        else:
            seconds = _jfr_duration(values.get("duration"))
            wait_total += seconds
            callers = [n for n in names if not STALL_SKIP.match(n)]
            key = f"{event['type'].split('.')[-1]} <- {callers[0] if callers else '?'}"
            waits[key] = waits.get(key, 0.0) + seconds
            chain = " <- ".join(callers[:6]) or "?"
            wait_chains[chain] = wait_chains.get(chain, 0.0) + seconds
    print(f"probe[{label}] stall windows: {[round(b - a, 2) for a, b in stalls]} s (total {stall_seconds:.1f} s); "
          f"server-thread CPU samples in them {cpu_total}; parked/waiting {wait_total:.2f} s", flush=True)
    for name, n in sorted(cpu_incl.items(), key=lambda kv: -kv[1])[:30]:
        print(f"probe[{label}] stall cpu {100.0 * n / max(cpu_total, 1):5.1f}% {n:5d} {name}", flush=True)
    for key, sec in sorted(waits.items(), key=lambda kv: -kv[1])[:15]:
        print(f"probe[{label}] stall wait {sec:7.2f} s {key}", flush=True)
    for chain, sec in sorted(wait_chains.items(), key=lambda kv: -kv[1])[:8]:
        print(f"probe[{label}] stall wait chain {sec:7.2f} s {chain}", flush=True)
    return {"stall_seconds": stall_seconds, "cpu_samples": cpu_total, "wait_seconds": wait_total,
            "cpu_inclusive": sorted(cpu_incl.items(), key=lambda kv: -kv[1])[:30],
            "waits": sorted(waits.items(), key=lambda kv: -kv[1])[:15]}


def run_arm(server_dir, datapack_dir, label, jar, smoothing, port, rcon_port, workdir):
    for old in (server_dir / 'mods').glob('smoothslopes-*.jar'):
        old.unlink()
    shutil.copy(jar, server_dir / 'mods' / Path(jar).name)
    level_name = f"hitch-{label}"
    if (server_dir / level_name).exists():
        raise RuntimeError(f"refusing to reuse an existing world at {server_dir / level_name}")
    ftf.write_server_properties(server_dir, port, rcon_port, level_name, smoothing)
    ftf.seed_datapack(server_dir, level_name, datapack_dir)
    log_path = workdir / f"hitch-{label}-server.log"
    process, log = run_pack_server(server_dir, log_path)
    result = {"label": label, "jar": Path(jar).name, "smoothing": smoothing}
    try:
        rcon(rcon_port, "gamerule spawnChunkRadius 0")
        time.sleep(30)
        idle = behind_warnings(log_path)
        result["startup_behind_ms_total"] = sum(ms for _, ms in idle)
        result["load"] = ({"jfr": "", "per_batch": [], "polls": [], "stalls": []} if FOCUS_LATE
                          else load_phase(rcon_port, server_dir, label, log_path, workdir))
        result["visibility"] = visibility_phase(rcon_port, server_dir, level_name, label)
        time.sleep(60)
        rcon(rcon_port, "save-all flush")
        time.sleep(5)
    finally:
        ftf.stop_server(process, log, rcon_port)
    result["coverage"] = coverage(server_dir, level_name)
    if not FOCUS_LATE:
        result["profile"] = hot_frames(Path(result["load"]["jfr"]), label, workdir)
        result["stall_profile"] = stall_frames(Path(result["load"]["jfr"]), label, result["load"]["stalls"])
    for row in result["load"]["per_batch"]:
        print(f"probe[{label}] load batch {row['batch']}: behind {row['behind_warnings']} warning(s), "
              f"{row['behind_ms_total']} ms total, max {row['behind_ms_max']} ms; tick p95 max "
              f"{row['tick_p95_max_ms']} ms, p99 max {row['tick_p99_max_ms']} ms, mean {row['tick_avg_mean_ms']} ms",
              flush=True)
    c = result["coverage"]
    print(f"probe[{label}] coverage: {c['total']} layered blocks in {c['chunks_with_layers']}/{c['chunks_saved']} "
          f"saved chunks; below -64: {c['deep']}, -64..159: {c['mid']}, >=160: {c['high']}; "
          f"Y range {c['min_y']}..{c['max_y']}", flush=True)
    return result


def summary_line(r):
    load = r["load"]["per_batch"]
    vis = r["visibility"]
    return (f"{r['label']}: behind total {sum(b['behind_ms_total'] for b in load)} ms "
            f"(batches {[b['behind_ms_total'] for b in load]}); tick p99 max per batch "
            f"{[b['tick_p99_max_ms'] for b in load]} ms; first layer p50/p95 per visibility batch "
            f"{[(v['first_layer_p50_s'], v['first_layer_p95_s']) for v in vis]} s; last change p95 "
            f"{[v['last_change_p95_s'] for v in vis]} s; chunks with layers {[v['chunks_with_layers'] for v in vis]}/36; "
            f"coverage total {r['coverage']['total']}, deep {r['coverage']['deep']}, high {r['coverage']['high']}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("server_dir")
    parser.add_argument("datapack_dir")
    parser.add_argument("--arm", action="append", required=True, help="label:jar:on|off")
    parser.add_argument("--out", default="hitch-probe")
    args = parser.parse_args()
    server_dir = Path(args.server_dir).resolve()
    datapack_dir = Path(args.datapack_dir).resolve()
    workdir = Path.cwd()
    (server_dir / 'user_jvm_args.txt').write_text('-Xmx6G\n')
    results = []
    for index, spec in enumerate(args.arm):
        label, jar, switch = spec.split(":")
        results.append(run_arm(server_dir, datapack_dir, label, Path(jar).resolve(), switch == "on",
                               25782 + index, 25792 + index, workdir))
        Path(f"{args.out}.json").write_text(json.dumps(results, indent=2))
    print("=== summary ===", flush=True)
    for r in results:
        print(summary_line(r), flush=True)
    for r in results:
        if r["smoothing"] and r["coverage"]["total"] == 0:
            raise RuntimeError(f"{r['label']}: smoothing on but no layered block saved in any batch")


if __name__ == '__main__':
    main()
