#!/usr/bin/env python3
# Speed test: checks the phone's conditions, restarts Hven with a fixed seed, runs bench/speed.jsonl (5 cases, ~7 min)
# and records the setup, speed and temperatures. Also the runner of quality_test.py. Spec: ../documentation/specs/speed-test.md
# Run: python3 evaluation/scripts/speed_test.py [--model qwen|gemma|lfm|lfm-think|lfm-q2|lfm-q2-think|lfm-iq3|lfm-q3] [--label TEXT]; any list: --cases FILE
# Compare: python3 evaluation/scripts/speed_test.py --compare [A B]
# Results: bench/results.jsonl (one line per run), bench/reports/<time>.md. Standard library only.
import argparse
import json
import re
import subprocess
import threading
import time
from pathlib import Path

from phone import ADB, APP, adb, ask, check, report

RESULTS = Path("bench/results.jsonl")
SETUP = f"/sdcard/Android/data/{APP}/files/test-setup.json"
SEED = 42
CLOCK = "2026-12-02T10:00"  # the time Hven sees: a Wednesday, so "Friday" is always 2026-12-04
COOL_C = 40.0  # a run starts once the chip (AP) is below this and the thermal status is 0
COOL_WAIT_S = 900  # after this, it starts anyway and the report says so


# Thermal status and the chip (AP), skin and battery temperatures right now.
def temps():
    out = adb("shell", "dumpsys thermalservice")
    hal = out.split("Current temperatures from HAL:")[-1].split("Current cooling devices")[0]
    found = re.findall(r"mValue=([\d.]+), mType=\d+, mName=(AP|SKIN|BAT),", hal)
    status = re.search(r"Thermal Status: (\d+)", out)
    return {"status": int(status.group(1)) if status else -1, **{name.lower(): float(v) for v, name in found}}


# On battery "stay awake" doesn't work and the speed changes, so every case needs the charger.
def charging():
    return bool(re.search(r"(AC|USB|Wireless) powered: true", adb("shell", "dumpsys battery")))


# Refuses to start if power saving is on; waits until the phone is charging and unlocked, then until it's cool.
# Returns the seconds spent cooling down.
def prepare_phone(strict=False):
    adb("shell", "svc power stayon true")
    if adb("shell", "settings get global low_power").strip() == "1":
        raise RuntimeError("power saving is on: turn it off")
    start = time.time()
    if not charging() or "isKeyguardShowing=true" in adb("shell", "dumpsys window"):
        print("Waiting for the phone to be charging and unlocked (up to 4 hours)", flush=True)
    while not charging() or "isKeyguardShowing=true" in adb("shell", "dumpsys window"):
        if time.time() - start > 4 * 3600:
            raise RuntimeError("the phone wasn't charging and unlocked within 4 hours")
        time.sleep(15)
    adb("shell", "svc power stayon true")
    start = time.time()
    while True:
        t = temps()
        if strict and (t["status"] < 0 or "ap" not in t):
            raise RuntimeError("required thermal sensors unavailable")
        if t["status"] <= 0 and t.get("ap", 0) < COOL_C:
            break
        if time.time() - start > COOL_WAIT_S:
            if strict:
                raise RuntimeError("cool-start conditions were not reached")
            print(f"Still warm after {COOL_WAIT_S // 60} min (AP {t.get('ap')} °C): starting anyway", flush=True)
            break
        print(f"Cooling down: AP {t.get('ap')} °C, thermal status {t['status']}", flush=True)
        time.sleep(30)
    return round(time.time() - start)


# Everything about the run that the app doesn't know: code versions, phone, battery, free RAM.
def outside_setup():
    def git(*args, cwd="."):
        return subprocess.run(["git", "-C", cwd, *args], capture_output=True, text=True).stdout.strip()
    battery = re.search(r"level: (\d+)", adb("shell", "dumpsys battery"))
    free = re.search(r"(\d+)", adb("shell", "grep MemAvailable /proc/meminfo"))
    return {
        "app_commit": git("rev-parse", "--short", "HEAD"),
        "app_changed": bool(git("status", "--porcelain", "--untracked-files=no")),
        "llama_cpp": git("rev-parse", "--short", "HEAD", cwd="third_party/llama.cpp"),
        "build": "debug",
        "phone": adb("shell", "getprop ro.product.model").strip(),
        "android": adb("shell", "getprop ro.build.version.release").strip(),
        "battery": int(battery.group(1)) if battery else None,
        "free_ram_mb": int(free.group(1)) // 1024 if free else None,
    }


START_TIMEOUT_S = 900  # without a saved copy, LFM Q2 reads the system prompt for over 5 minutes on the M35


# Starts Hven fresh with the model, a seed and the benchmark clock; returns the setup it writes once it's ready.
def restart_app(model, extras="", seed=SEED):
    adb("shell", f"am force-stop {APP}; rm -f {SETUP}")
    adb("logcat", "-c")
    adb("shell", f"am start -n {APP}/.MainActivity --es model {model} --ei seed {seed} --es clock {CLOCK}{extras}")
    end = time.time() + START_TIMEOUT_S
    while time.time() < end:
        time.sleep(3)
        running = adb("shell", f"pidof {APP} || true").strip()
        text = adb("shell", f"cat {SETUP} 2>/dev/null || true").strip()
        if text:
            try:
                setup = json.loads(text)
            except json.JSONDecodeError:
                continue
            if not setup["ready"]:
                raise RuntimeError(f"Hven startup failed: {setup.get('error', 'could not load the model or system prompt')}")
            return setup
        if not running:
            raise RuntimeError("Hven died while loading: probably out of memory")
    raise RuntimeError(f"Hven wasn't ready after {START_TIMEOUT_S // 60} minutes")


# Reads the temperatures every 5 seconds in the background, for the curve in the results.
class Sampler(threading.Thread):
    def __init__(self):
        super().__init__(daemon=True)
        self.samples, self.done, self.start_time = [], threading.Event(), time.time()

    def run(self):
        while not self.done.wait(5):
            try:
                self.samples.append({"s": round(time.time() - self.start_time), **temps()})
            except Exception:
                pass


# Where the time went, e.g. "model 2.1 + find_files 0.3 + model 4.0".
def step_times(steps):
    return " + ".join(f"model {s['model_s']:.1f}" if "model_s" in s else f"{s['tool']} {s['tool_s']:.1f}" for s in steps)


# Answer speed in tok/s over the first and the last 50 tokens of the longest step (from its [tokens, ms] curve).
def speed_start_end(steps):
    curve = max((s["curve"] for s in steps if "curve" in s), key=len, default=[])
    if len(curve) < 2:
        return None, None
    (t1, ms1), (ta, msa), (tb, msb) = curve[0], curve[-2], curve[-1]
    return round(t1 * 1000 / ms1, 1), round((tb - ta) * 1000 / (msb - msa), 1)


# One case's numbers: pass or fail, times, tokens and speeds, memory, chip temperature before and after.
def measure(case, answer, fails, ap_before, ap_after):
    row = {"name": case["name"], "passed": not fails, "fails": fails, "ap_before": ap_before, "ap_after": ap_after}
    if answer:
        def per_second(tokens, ms):
            return round(tokens * 1000 / ms, 1) if ms else 0
        row["speed_start"], row["speed_end"] = speed_start_end(answer["steps"])
        row.update(result=answer["result"], steps=step_times(answer["steps"]))
        row.update(
            first_word=round(answer["first_word"], 1), seconds=round(answer["seconds"], 1),
            prompt_tokens=int(answer["prompt_tokens"]), prompt_tps=per_second(answer["prompt_tokens"], answer["prompt_ms"]),
            answer_tokens=int(answer["answer_tokens"]), answer_tps=per_second(answer["answer_tokens"], answer["answer_ms"]),
            rss_mb=answer["rss_mb"], swap_mb=answer["swap_mb"], read_mb=answer.get("storage_read_mb"),
        )
    return row


# Runs every case once, on a fresh app start. Returns the run's record; a stopped run keeps what it has.
def run_once(cases, cases_file, version, label, timeout, model, extras="", pause=0):
    record = {"cases_file": cases_file, "version": version, "time": time.strftime("%Y-%m-%d %H:%M"), "label": label, "seed": SEED,
              "pause": pause}
    record["cooling_s"] = prepare_phone()
    record["start_temps"] = temps()
    record["setup"] = outside_setup()
    record["setup"].update(restart_app(model, extras))
    record["setup"]["model_name"] = model
    sampler = Sampler()
    sampler.start()
    record["cases"], parts = [], []
    try:
        for case in cases:
            time.sleep(max(case.get("wait", 0), pause))
            message = case["message"]
            if case.get("text"):
                message += "\n\n" + Path(case["text"]).read_text()[:case["chars"]]
            if not charging():
                raise RuntimeError("the charger was unplugged")
            ap_before = temps().get("ap")
            answer = ask(message, case.get("new_chat", True), timeout)
            fails = check(case, answer)
            if case.get("no_tool") and answer and any(re.search(r"<\|?tool_call>|<\|tool_call_start\|>|\[TOOL_CALLS\]", out) for out in answer["outputs"]):
                fails.append("called a tool")
            if answer and answer["result"] != case.get("result", "done"):
                fails.append(f"ended with {answer['result']}")
            row = measure(case, answer, fails, ap_before, temps().get("ap"))
            record["cases"].append(row)
            parts.append(report(case, answer, fails))
            print(f"{'PASS' if not fails else 'FAIL'} {case['name']}: first word {row.get('first_word')} s, "
                  f"total {row.get('seconds')} s" + (f" ({'; '.join(fails)})" if fails else ""), flush=True)
    except (subprocess.CalledProcessError, RuntimeError) as e:
        record["stopped"] = str(e)
        print(f"Stopped: {e}", flush=True)
    sampler.done.set()
    record["temps"] = sampler.samples
    log = adb("logcat", "-d", "-s", "hven").splitlines()
    record["setup"]["walked"] = [l.split("find_files: ", 1)[1] for l in log if "find_files: walked" in l]
    with RESULTS.open("a") as f:
        f.write(json.dumps(record) + "\n")
    number = len(RESULTS.read_text().splitlines())
    out = Path("bench/reports") / time.strftime("%Y%m%d-%H%M%S.md")
    out.parent.mkdir(exist_ok=True)
    out.write_text(summary(number, record) + "\n" + "\n".join(parts))
    print(f"Run {number} saved: {out}", flush=True)


# The top of the report: setup, conditions, temperatures and one table row per case.
def summary(number, r):
    temps_seen = r["temps"] or [r["start_temps"]]
    lines = [f"# Benchmark run {number}: {r['time']}, {r.get('cases_file', 'bench/cases.jsonl')} v{r['version']}"
             + (f", {r['label']}" if r["label"] else ""), "", f"Passed per group: {groups(r)}", ""]
    if r.get("stopped"):
        lines += [f"**Stopped early:** {r['stopped']}", ""]
    lines += ["## Setup", ""] + [f"- {k}: {v}" for k, v in r["setup"].items()] + [""]
    lines += [
        "## Temperatures", "",
        f"- Cooling wait before the start: {r['cooling_s']} s. At the start: {r['start_temps']}",
        f"- Highest during the run: AP {max(t.get('ap', 0) for t in temps_seen)} °C, "
        f"skin {max(t.get('skin', 0) for t in temps_seen)} °C, battery {max(t.get('bat', 0) for t in temps_seen)} °C, "
        f"thermal status {max(t['status'] for t in temps_seen)}", "",
        "## Cases", "",
        "| case | pass | first word s | total s | steps s | prompt tok | prompt tok/s | answer tok | answer tok/s "
        "| tok/s start → end | AP °C | swap MB | read MB |",
        "|---|---|---|---|---|---|---|---|---|---|---|---|---|",
    ]
    for c in r["cases"]:
        lines.append(f"| {c['name']} | {'yes' if c['passed'] else 'no'} | {c.get('first_word', '-')} | {c.get('seconds', '-')} | "
                     f"{c.get('steps', '-')} | {c.get('prompt_tokens', '-')} | {c.get('prompt_tps', '-')} | "
                     f"{c.get('answer_tokens', '-')} | {c.get('answer_tps', '-')} | "
                     f"{c.get('speed_start') or '-'} → {c.get('speed_end') or '-'} | "
                     f"{c['ap_before']} → {c['ap_after']} | {c.get('swap_mb', '-')} | {c.get('read_mb', '-')} |")
    return "\n".join(lines) + "\n\n## Answers\n"


# Passed cases per group (the name before "/"), e.g. "math 4/5, world 8/8".
def groups(r):
    counts = {}
    for c in r["cases"]:
        group = c["name"].split("/")[0]
        passed, total = counts.get(group, (0, 0))
        counts[group] = (passed + c["passed"], total + 1)
    return ", ".join(f"{g} {p}/{t}" for g, (p, t) in counts.items())


# Prints two runs side by side: what differs in the setup, then each case both had.
def compare(numbers):
    runs = [json.loads(l) for l in RESULTS.read_text().splitlines()]
    a, b = numbers or [len(runs) - 1, len(runs)]
    ra, rb = runs[a - 1], runs[b - 1]
    for n, r in ((a, ra), (b, rb)):
        print(f"Run {n}: {r['time']} {r.get('cases_file', 'bench/cases.jsonl')} v{r['version']} {r['label']}\n  passed: {groups(r)}")
    print()
    for key in sorted(set(ra["setup"]) | set(rb["setup"])):
        va, vb = ra["setup"].get(key), rb["setup"].get(key)
        if va != vb and key not in ("time_ms", "battery", "free_ram_mb"):
            print(f"  {key}: {va} → {vb}")
    print(f"\n{'case':26} {'first word s':>14} {'total s':>14} {'prompt tok/s':>14} {'answer tok/s':>14}  pass")
    by_name = {c["name"]: c for c in ra["cases"]}
    for cb in rb["cases"]:
        ca = by_name.get(cb["name"])
        if not ca:
            continue
        cols = [f"{ca.get(k, '-')} → {cb.get(k, '-')}" for k in ("first_word", "seconds", "prompt_tps", "answer_tps")]
        passed = f"{'yes' if ca['passed'] else 'no'} → {'yes' if cb['passed'] else 'no'}"
        print(f"{cb['name']:26} " + " ".join(f"{c:>14}" for c in cols) + f"  {passed}")
    for name, r in ((a, ra), (b, rb)):
        print(f"\nRun {name} highest AP {max((t.get('ap', 0) for t in r['temps']), default='-')} °C, "
              f"thermal status {max((t['status'] for t in r['temps']), default='-')}", end="")
    print()


# Runs the cases file (default: cases) on the phone, or compares two saved runs.
def main(cases="bench/speed.jsonl"):
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", default="qwen", choices=["qwen", "gemma", "lfm", "lfm-think", "lfm-q2", "lfm-q2-think", "lfm-iq3", "lfm-q3"], help="the model Hven runs")
    parser.add_argument("--cases", default=cases, help="the case file")
    parser.add_argument("--prompt-threads", type=int, help="threads for reading prompts, 0 = all fast cores (app default: 0)")
    parser.add_argument("--generation-threads", type=int, help="threads for writing answers (app default: 2)")
    parser.add_argument("--prefetch-threads", type=int, help="threads reading experts early, 0 = off (app default: 4)")
    parser.add_argument("--warm-mb", type=int, help="MB of experts read back after each answer (app default: 0)")
    parser.add_argument("--pause", type=int, default=0, help="seconds to wait before each message, like a person typing")
    parser.add_argument("--prompt-chunk", type=int, help="prompt tokens computed together (app default: 512)")
    parser.add_argument("--limit", action="append", default=[], metavar="NAME=VALUE",
                        help="a limit of the agent loop (Limits.kt), e.g. context=8192 or history_tokens=1024; repeatable")
    parser.add_argument("--random-access", action="store_true", help="tell Android the model file is read in random order")
    parser.add_argument("--no-prefix-cache", action="store_true", help="read the system prompt instead of using the saved copy")
    parser.add_argument("--no-pin", action="store_true", help="let Android place the model's threads (app default: pinned)")
    parser.add_argument("--runs", type=int, default=1, help="how many times to run every case")
    parser.add_argument("--label", default="", help="a note for this run, e.g. 'M3' or '4 threads'")
    parser.add_argument("--only", default="", help="run only cases whose name starts with one of these, comma-separated (e.g. speed,tool/find_files)")
    parser.add_argument("--timeout", type=int, default=600, help="seconds to wait for one answer (starting Hven has its own limit)")
    parser.add_argument("--compare", type=int, nargs="*", help="compare two runs (default: the last two)")
    args = parser.parse_args()
    if args.compare is not None:
        return compare(args.compare)
    lines = Path(args.cases).read_text().splitlines()
    version = int(lines[0].split()[-1])
    cases = [json.loads(l) for l in lines if l.strip() and not l.startswith("#")]
    cases = [c for c in cases if any(c["name"].startswith(o) for o in args.only.split(","))]
    extras = "".join(f" --ei {name} {value}" for name, value in
                     [("prompt_threads", args.prompt_threads), ("generation_threads", args.generation_threads),
                      ("prompt_chunk", args.prompt_chunk), ("warm_mb", args.warm_mb)] if value is not None)
    extras += f" --ei prefetch_threads {args.prefetch_threads}" if args.prefetch_threads is not None else ""
    extras += "".join(" --ei {} {}".format(*limit.split("=")) for limit in args.limit)
    extras += " --ez random_access true" if args.random_access else ""
    extras += " --ez pin false" if args.no_pin else ""
    extras += " --ez prefix_cache false" if args.no_prefix_cache else ""
    for i in range(args.runs):
        print(f"== Run {i + 1} of {args.runs}", flush=True)
        try:
            run_once(cases, args.cases, version, args.label + (f" (only {args.only})" if args.only else ""), args.timeout,
                     args.model, extras, args.pause)
        except (subprocess.CalledProcessError, RuntimeError) as e:
            print(f"Couldn't start: {e}", flush=True)
            break
    subprocess.run([ADB, "shell", "svc power stayon false"], capture_output=True)


if __name__ == "__main__":
    main()
