#!/usr/bin/env python3
# Measures the phone's real hardware ceilings with evaluation/fingerprint: cores, memory, storage, kernel speed per weight
# format and per core mix, heat. It runs in the background on the phone, so a dropped adb link loses nothing: rerun
# with --pull. Results: bench/fingerprint/<phone>-<time>.jsonl and .md. Spec: ../documentation/specs/fingerprint.md
import argparse
import json
import subprocess
import time
from datetime import datetime
from pathlib import Path

from phone import ADB, APP

ROOT = Path(__file__).resolve().parents[2]
SDK = Path.home() / "Android/Sdk"
CMAKE = SDK / "cmake/3.31.6/bin"
NDK = SDK / "ndk/29.0.14206865"
BUILD = ROOT / "build/fingerprint"
OUT = ROOT / "bench/fingerprint"
PHONE = "/data/local/tmp/hven-fingerprint"


# Runs an adb command with a timeout (a dropped Wi-Fi link can hang adb) and returns what it printed.
def adb(*args, timeout=120):
    return subprocess.run([ADB, *args], capture_output=True, text=True, errors="replace", check=True,
                          timeout=timeout).stdout


# Builds the phone program with the NDK and returns its path.
def build(arch):
    subprocess.run([CMAKE / "cmake", "-S", ROOT / "evaluation/fingerprint", "-B", BUILD, "-G", "Ninja",
                    f"-DCMAKE_MAKE_PROGRAM={CMAKE / 'ninja'}",
                    f"-DCMAKE_TOOLCHAIN_FILE={NDK / 'build/cmake/android.toolchain.cmake'}",
                    "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-29", "-DCMAKE_BUILD_TYPE=Release",
                    f"-DFP_ARCH={arch}"], check=True, stdout=subprocess.DEVNULL)
    subprocess.run([CMAKE / "cmake", "--build", BUILD], check=True, stdout=subprocess.DEVNULL)
    return BUILD / "fingerprint"


# Stops the app (it would hold RAM and the model file), keeps the screen on, starts the program in the background.
def start(binary, parts, heat_seconds):
    adb("shell", f"am force-stop {APP}")
    adb("shell", "svc power stayon true")
    adb("shell", f"mkdir -p {PHONE}")
    adb("push", str(binary), f"{PHONE}/fingerprint", timeout=600)
    adb("shell", f"cd {PHONE} && chmod 755 fingerprint && rm -f results.jsonl log.txt io-test.bin && "
                 f"(setsid nohup ./fingerprint {parts} {heat_seconds} > results.jsonl 2> log.txt < /dev/null &)")


# Waits until the program prints "done" (or stops), riding out adb drops; returns its result lines.
def wait():
    seen = None
    while True:
        try:
            lines = adb("shell", f"cat {PHONE}/results.jsonl").splitlines()
            running = adb("shell", "pidof fingerprint || true").strip()
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            print(f"{time.strftime('%H:%M:%S')}  adb not reachable; reconnect with adb connect, retrying in 30 s")
            time.sleep(30)
            continue
        rows = [json.loads(line) for line in lines if line.startswith("{") and line.endswith("}")]
        last = rows[-1]["part"] if rows else "starting"
        if last != seen:
            print(f"{time.strftime('%H:%M:%S')}  {last} ({len(rows)} lines)")
            seen = last
        if last == "done":
            return rows
        if not running:
            print("The program stopped before finishing. Its log:\n" + adb("shell", f"cat {PHONE}/log.txt"))
            return rows
        time.sleep(15)


# A short Markdown summary of one run: the phone's ceilings.
def summary(rows):
    part = lambda name: [r for r in rows if r["part"] == name]
    out = []
    for i in part("info"):
        out += [f"# {i['manufacturer']} {i['model']} ({i['soc'].strip()}, Android {i['android']})", "",
                "- Clusters, fastest first: " + "; ".join(f"cores {c['cores']} up to {c['max_mhz']} MHz"
                                                          for c in i["clusters"]),
                f"- CPU parts: {', '.join(i['cpu_parts'])}",
                f"- CPU features: {i['features']}",
                f"- What the ggml build uses: {i['ggml']}",
                "- RAM: " + ", ".join(i["meminfo"].split("\n")),
                f"- Cores allowed: this program {i['allowed_cpus']}, the app in front {i['cpuset_top_app']}, "
                f"in background {i['cpuset_background']}",
                f"- Storage: {i['disk']} {i['ufs_props']}".rstrip(),
                f"- At the start: CPU {i.get('cpu_c')} °C, battery {i.get('battery_c')} °C, skin {i.get('skin_c')} °C, "
                f"thermal status {i.get('thermal_status')} (0 = no throttling)", ""]
    mem = sorted(part("mem"), key=lambda r: -r["gbps"])
    if mem:
        out += ["## Memory read bandwidth, GB/s by core mix (cores per cluster, fastest first)", "",
                ", ".join(f"{r['recipe']}: {r['gbps']:.1f}" for r in mem), ""]
    io = part("io")
    if io:
        out += ["## Storage reads, MB/s (random, file dropped from cache first; * = it stayed cached, not valid)", "",
                "| cores | block | 1 thread | 2 | 4 | 8 |", "|---|---|---|---|---|---|"]
        for cores in ("fast", "slow"):
            for block in (4, 64, 512, 2048):
                cells = [f"{r['mbps']:.0f}" + ("*" if r["resident_before"] > 0.05 else "") for r in io
                         if r.get("cores") == cores and r.get("block_kb") == block and not r.get("sequential")]
                if cells:
                    out.append(f"| {cores} | {block} KB | " + " | ".join(cells) + " |")
        out += [""] + [f"Sequential 2 MB reads, 1 thread: {r['mbps']:.0f} MB/s" for r in io if r.get("sequential")]
        out += [f"Sequential write of 1 GB, with fsync: {r['write_mbps']:.0f} MB/s" for r in io if "write_mbps" in r]
        out += [f"Error: {r['error']}" for r in io if "error" in r] + [""]
    kernels = part("kernels")
    if kernels:
        mixes = list(dict.fromkeys(r["recipe"] for r in kernels))
        out += ["## Matrix multiply per weight format", "",
                "Writing: one token through 2048 x 16384 weights, GB/s of weights read. Prompt: 512 tokens through "
                "2048 x 2048, GFLOPS. Columns: core mix.", "",
                "| format | bits/weight | " + " | ".join(f"write {m}" for m in mixes) + " | "
                + " | ".join(f"prompt {m}" for m in mixes) + " |", "|" + "---|" * (2 + 2 * len(mixes))]
        for key in dict.fromkeys((r["type"], r["repacked"]) for r in kernels):
            rs = {r["recipe"]: r for r in kernels if (r["type"], r["repacked"]) == key}
            bits = next(iter(rs.values()))["bits_per_weight"]
            out.append(f"| {key[0]}{' repacked' if key[1] else ''} | {bits:.2f} | "
                       + " | ".join(f"{rs[m]['token_gbps']:.1f}" if m in rs else "" for m in mixes) + " | "
                       + " | ".join(f"{rs[m]['prompt_gflops']:.0f}" if m in rs else "" for m in mixes) + " |")
        out.append("")
    for name, repacked in [(name, repacked) for name in ("recipes", "moe") for repacked in (0, 1)]:
        rs = [r for r in part(name) if r["repacked"] == repacked]
        if rs:
            write = sorted(rs, key=lambda r: r["token_ms"])[:5]
            prompt = sorted(rs, key=lambda r: r["prompt_ms"])[:5]
            title = ("LFM's experts, " if name == "moe" else "") + "Q4_0" + (" repacked" if repacked else "")
            out += [f"## Core mixes, {title} (best 5 of {len(rs)})", "",
                    "- Writing: " + ", ".join(f"{r['recipe']} {r['token_gbps']:.1f} GB/s" for r in write),
                    "- Prompt: " + ", ".join(f"{r['recipe']} {r['prompt_gflops']:.0f} GFLOPS" for r in prompt), ""]
    heat = part("heat")
    if heat:
        first, last = heat[0], heat[-1]
        out += ["## Heat (sustained prompt load)", "",
                f"{first['prompt_gflops']:.0f} GFLOPS at the start, {last['prompt_gflops']:.0f} after "
                f"{last['seconds']:.0f} s ({100 * (last['prompt_gflops'] / first['prompt_gflops'] - 1):+.0f}%). "
                f"Clocks {first['cluster_mhz']} -> {last['cluster_mhz']} MHz. CPU {first.get('cpu_c')} -> "
                f"{last.get('cpu_c')} °C, skin {first.get('skin_c')} -> {last.get('skin_c')} °C, battery "
                f"{first.get('battery_c')} -> {last.get('battery_c')} °C, thermal status {first.get('thermal_status')} -> "
                f"{last.get('thermal_status')}.", ""]
    return "\n".join(out)


def main():
    p = argparse.ArgumentParser(description="Measures the phone's hardware ceilings (about 15 min plus heat).")
    p.add_argument("--parts", default="info,mem,io,kernels,recipes,moe,heat")
    p.add_argument("--heat-seconds", type=int, default=600)
    p.add_argument("--arch", default="armv8.2-a+dotprod", help="CPU target of the build; the app's by default")
    p.add_argument("--pull", action="store_true", help="don't start; wait for the running program, save its results")
    p.add_argument("--summary", type=Path, help="only print the summary of a saved .jsonl")
    args = p.parse_args()
    if args.summary:
        print(summary([json.loads(line) for line in args.summary.read_text().splitlines()]))
        return
    if not args.pull:
        start(build(args.arch), args.parts, args.heat_seconds)
    rows = wait()
    adb("shell", "svc power stayon false")
    info = next((r for r in rows if r["part"] == "info"), {})
    OUT.mkdir(parents=True, exist_ok=True)
    path = OUT / f"{info.get('model', 'phone').replace(' ', '-')}-{datetime.now():%Y%m%d-%H%M%S}.jsonl"
    path.write_text("".join(json.dumps(r) + "\n" for r in rows))
    text = summary(rows)
    path.with_suffix(".md").write_text(text + "\n")
    print(text + f"\nSaved {path} and its .md")


if __name__ == "__main__":
    main()
