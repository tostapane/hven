#!/usr/bin/env python3
# Runs a bounded, resumable series of Hven benchmarks on one physical Android phone.
# From hven/: python3 evaluation/scripts/bench.py --plan bench/plan.json --until 07:00
import argparse
import fcntl
import hashlib
import json
import math
import os
import re
import shlex
import signal
import subprocess
import sys
import time
import uuid
from datetime import datetime, timedelta
from pathlib import Path

from speed_test import CLOCK, COOL_C, Sampler, charging, outside_setup, prepare_phone, restart_app, temps
from bench_cases import MISSING, VERSION, cases_for, errors
from bench_report import morning_report
from phone import ADB, ANSWERS, APP, adb

ROOT = Path(__file__).resolve().parents[2]
DEVICE_DIR = f"/sdcard/Android/data/{APP}/files"
MODELS = {"qwen": "Qwen3.5-2B-Q4_K_M.gguf", "gemma": "gemma-4-E2B_q4_0-it.gguf",
          "lfm": "LFM2.5-8B-A1B-Q4_0.gguf", "lfm-think": "LFM2.5-8B-A1B-Q4_0.gguf",
          "lfm-q2": "LFM2.5-8B-A1B-UD-Q2_K_XL.gguf", "lfm-q2-think": "LFM2.5-8B-A1B-UD-Q2_K_XL.gguf",
          "lfm-iq3": "LFM2.5-8B-A1B-UD-IQ3_XXS.gguf", "lfm-q3": "LFM2.5-8B-A1B-UD-Q3_K_M.gguf"}
KNOBS = {"prompt_threads": "pt", "generation_threads": "gt", "prefetch_threads": "pf",
         "prompt_chunk": "chunk", "warm_mb": "warm", "random_access": "random",
         "pause": "pause", "bench_counters": "counters", "repack_non_experts": "repack",
         "dashboard": "dash", "prefix_cache": "prefix",
         "context": "ctx", "attempts": "calls", "step_tokens": "step", "message_tokens": "msg",
         "answer_tokens": "ans", "history_tokens": "hist", "failures": "fails"}  # the last two lines: Limits.kt


# Stops active device work when the operator's wall-clock budget expires.
class Deadline(Exception):
    pass


# Interrupts both Python waits and blocking adb subprocesses at the stop time.
def expire(signum, frame):
    raise Deadline("stop time reached")


# Persists a complete JSON document even if the runner is interrupted while writing it.
def save(path, data):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    tmp.replace(path)


# Validates the plan before changing phone state or reserving benchmark names.
def validate(plan):
    if not isinstance(plan, dict) or set(plan) - {"suite", "profiles", "seeds"}:
        raise ValueError("expected suite, seeds and profiles in the plan")
    if plan.get("suite") not in ("tune", "confirm", "full", "knowledge", "files", "memory", "all"):
        raise ValueError("suite must be tune, confirm, full, knowledge, files, memory or all")
    seeds = plan.get("seeds")
    if not isinstance(seeds, list) or not seeds or any(type(s) is not int or not 0 <= s < 2**31 for s in seeds):
        raise ValueError("seeds must be a list of whole numbers from 0, one per round")
    if not isinstance(plan.get("profiles"), list) or not plan["profiles"]:
        raise ValueError("supply at least one profile; the first is the baseline")
    names = set()
    for p in plan["profiles"]:
        if not isinstance(p, dict) or set(p) - ({"name", "model"} | KNOBS.keys()):
            raise ValueError(f"unknown profile fields: {p}")
        name = p.get("name", "")
        if not isinstance(name, str) or not re.fullmatch(r"[a-zA-Z0-9_-]+", name) or name in names:
            raise ValueError("profile names must be unique letters, digits, underscores or hyphens")
        names.add(name)
        if p.get("model") not in MODELS:
            raise ValueError(f"unknown model in {name}")
        if "repack_non_experts" in p and p["model"] not in ("lfm", "lfm-think"):
            raise ValueError("repack_non_experts requires the LFM Q4 file")
        for k in KNOBS.keys() & p.keys():
            v = p[k]
            if k in ("random_access", "bench_counters", "repack_non_experts", "dashboard", "prefix_cache"):
                if type(v) is not bool:
                    raise ValueError(f"{k} must be true or false")
            elif type(v) is not int or v < (0 if k in ("prefetch_threads", "warm_mb", "pause", "history_tokens") else 1) or v > 2**31 - 1:
                raise ValueError(f"invalid {k} in {name}")
    return plan


# One round per seed: every configuration runs with that seed before any starts the next one.
def jobs(plan):
    profiles = plan["profiles"]
    for index, seed in enumerate(plan["seeds"]):
        offset = index % len(profiles)
        for profile in profiles[offset:] + profiles[:offset]:
            yield index + 1, seed, profile


# Reserves both raw/report stems without replacing a previous day's or campaign's artifacts.
def allocate(directory, profile, seed):
    params = "-".join(f"{slug}{int(profile[key])}" for key, slug in KNOBS.items() if key in profile) or "default"
    stem = f"bench-{profile['model']}-{params}-seed{seed}-{datetime.now():%m%d%y}"
    counter = 1
    while True:
        suffix = "" if counter == 1 else f"({counter})"
        path = directory / f"{stem}{suffix}.json"
        if not path.with_suffix(".md").exists():
            try:
                path.touch(exist_ok=False)
                return path
            except FileExistsError:
                pass
        counter += 1


# Includes workload, passage, checks and runner revisions in the resumable campaign identity.
def suite_hash(suite):
    files = [Path(__file__), *(Path(__file__).with_name(f"{name}.py") for name in ("speed_test", "bench_cases", "phone")),
             Path("bench/long-text.txt")]
    files += [Path(f"bench/{name}.jsonl") for name, used in
              (("cases", suite in ("full", "all")), ("knowledge", suite in ("knowledge", "all")), ("files", suite in ("files", "all")),
               ("memory", suite == "memory"))
              if used]
    digest = hashlib.sha256()
    for path in files:
        digest.update(path.read_bytes())
    return digest.hexdigest()


# Sends an Android intent with properly quoted string extras through adb's remote shell.
def intent(extras):
    args = ["am", "start", "-n", f"{APP}/.MainActivity"]
    for key, value in extras.items():
        kind = "--ez" if type(value) is bool else "--ei" if type(value) is int else "--es"
        args.extend([kind, key, str(value).lower() if type(value) is bool else str(value)])
    return adb("shell", shlex.join(args))


# Each request has its own ID so a delayed answer cannot be credited to a later case.
def request(extras, timeout):
    ident = uuid.uuid4().hex
    snapshot = "bench_snapshot" in extras
    intent({**extras, "bench_snapshot" if snapshot else "bench_id": ident, "overnight": True})
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        time.sleep(1)
        line = adb("shell", f"tail -n 1 {ANSWERS} 2>/dev/null || true").strip()
        try:
            reply = json.loads(line) if line else {}
        except json.JSONDecodeError:
            continue
        if reply.get("bench_id") == ident:
            kind = "snapshot" if snapshot else "answer"
            if reply.get("kind") != kind:
                raise RuntimeError(f"wrong response type for {kind}")
            return reply["snapshot"] if snapshot else reply
        if not adb("shell", f"pidof {APP} || true").strip():
            raise RuntimeError("Hven process exited during the case")
    raise TimeoutError(f"no correlated answer within {timeout}s")


# Pins the device and records the installed APK identity and device build before taking timings.
def connect(state, path):
    adb("wait-for-device")
    serial = adb("get-serialno").strip()
    if serial in ("", "unknown"):
        raise RuntimeError("adb needs exactly one authorized device")
    os.environ["ANDROID_SERIAL"] = serial
    previous = state.get("serial")
    if previous and previous != serial:
        raise RuntimeError(f"expected {previous}, got {serial}")
    apk = adb("shell", f"pm path {APP}").splitlines()
    if not apk or not apk[0].startswith("package:"):
        raise RuntimeError("Hven debug APK is missing")
    identity = {"apk_sha256": file_hash(apk[0].removeprefix("package:")),
                "android_build": adb("shell", "getprop ro.build.fingerprint").strip(),
                "soc": adb("shell", "getprop ro.soc.model").strip() or adb("shell", "getprop ro.hardware").strip()}
    if state.get("device") and state["device"] != identity:
        raise RuntimeError("installed APK or phone build changed; start a new campaign")
    state.update(serial=serial, device=identity)
    adb("shell", f"mkdir -p {DEVICE_DIR}")
    adb("push", "bench/long-text.txt", f"{DEVICE_DIR}/bench-long-text.txt")
    save(path, state)


# Hashes a phone file outside the measured phases. The slow full GGUF hash is cached per campaign.
def file_hash(remote):
    value = adb("shell", f"sha256sum {shlex.quote(remote)}").split()[0]
    if not re.fullmatch(r"[0-9a-f]{64}", value):
        raise RuntimeError(f"could not identify {remote}")
    return value


# Uses cached GGUF hashes while size, modification time and inode on the pinned device agree.
def model_identity(state, path, alias):
    filename = MODELS[alias]
    remote = shlex.quote(f"{DEVICE_DIR}/{filename}")
    stat = adb("shell", f"stat -c '%s:%Y:%i' {remote}").strip()
    model = state["models"].get(filename)
    if model and model["stat"] != stat:
        raise RuntimeError(f"{filename} changed; start a new campaign")
    if not model:
        model = {"stat": stat, "sha256": file_hash(f"{DEVICE_DIR}/{filename}")}
        state["models"][filename] = model
        save(path, state)
    return model["sha256"]


# Runs and checkpoints one case at a time. An interrupted repeat is restarted from a fresh app.
# place: which profile of how many this is in its round, for the phone's dashboard.
def run_attempt(path, state, campaign, profile, record, timeout, place):
    alias = profile["model"]
    sha = model_identity(state, campaign, alias)
    record["cooling_s"] = prepare_phone(strict=True)
    record["start_temps"] = temps()
    if record["start_temps"].get("ap", 99) >= COOL_C or record["start_temps"]["status"] != 0:
        raise RuntimeError("start temperature changed before the repeat")
    requested = {k: v for k, v in profile.items() if k in KNOBS and k != "pause"}
    extras = f" --ez overnight true --es bench_missing {MISSING}"
    for key, value in requested.items():
        extras += f" --ez {key} {str(value).lower()}" if type(value) is bool else f" --ei {key} {value}"
    cases = cases_for(state["plan"]["suite"])
    sampler = Sampler()

    # Where the run is, as the dashboard shows it. The temperature is one the runner measured anyway.
    def progress(number, name, measured):
        return json.dumps({"suite": state["plan"]["suite"], "case": number, "cases": len(cases), "name": name, **place,
                           "round": record["round"], "rounds": len(state["plan"]["seeds"]),
                           "elapsed_s": round(time.time() - sampler.start_time), "battery_c": measured.get("bat")})
    extras += f" --es bench_progress {shlex.quote(progress(0, '', record['start_temps']))}"
    sampler.start()
    try:
        setup = outside_setup() | state["device"] | {"serial": state["serial"], "gguf_sha256": sha}
        started = restart_app(alias, extras, record["seed"])
        if started["prefix"].get("result") == "miss":
            # Hven just spent minutes reading the system prompt. Measure a normal start: cool down and start once more.
            print(f"No saved system prompt ({started['prefix'].get('reason')}): starting again", flush=True)
            record["prefix_miss"] = started["prefix"]
            record["cooling_s"] += prepare_phone(strict=True)
            record["start_temps"] = temps()
            sampler.samples.clear()  # the heat of the first start isn't part of the run
            sampler.start_time = time.time()
            started = restart_app(alias, extras, record["seed"])
        setup.update(started)
        record["setup"] = setup
        if setup.get("overnight") is not True:
            raise RuntimeError("installed Hven lacks overnight quiet mode")
        for key, value in {"model_key": alias, "model": MODELS[alias], "seed": record["seed"], "clock": CLOCK, **requested}.items():
            if setup.get(key) != value:
                raise RuntimeError(f"expected {key}={value!r}, Hven reported {setup.get(key)!r}")
        if "repack_non_experts" in requested:
            packed = setup.get("repacked_weight_bytes")
            experts = setup.get("expert_weight_bytes")
            if type(packed) is not int or packed < 0 or bool(packed) != requested["repack_non_experts"]:
                raise RuntimeError(f"unexpected repacked weight bytes: {packed}")
            if type(experts) is not int or experts <= 0 or setup.get("mapped_expert_bytes") != experts:
                raise RuntimeError("LFM experts are not all file-mapped")
            if setup.get("loaded", {}).get("prefetch_threads") != setup.get("prefetch_threads"):
                raise RuntimeError("LFM expert prefetch did not start with the requested threads")
        if not setup.get("fixture", {}).get("ready"):
            raise RuntimeError(f"fixture unavailable: {setup.get('fixture')}")
        for number, case in enumerate(cases, 1):
            row = {"name": case["name"], "message": case["message"]}
            record["running"] = case["name"]  # stays in the record if the app dies here
            wait = max(case.get("wait", 0), profile.get("pause", 0))
            if wait:
                row["idle_before"] = request({"bench_snapshot": True}, timeout)
                time.sleep(wait)
                row["idle_after"] = request({"bench_snapshot": True}, timeout)
            if not charging() or "mWakefulness=Awake" not in adb("shell", "dumpsys power") or "isKeyguardShowing=true" in adb("shell", "dumpsys window"):
                raise RuntimeError("phone must remain plugged in, awake and unlocked")
            message = case["message"]
            if case.get("text"):
                message += "\n\n" + Path(case["text"]).read_text()[:case["chars"]]
            fields = {"send": message, "new_chat": case.get("new_chat", True)}
            fields.update({key: case[key] for key in ("shared", "keep_test_data", "temporary", "refuse") if key in case})
            if "probe" in case:
                p, n = case["probe"]
                fields.update(bench_prompt=p, bench_output=n, bench_raw=p <= 64)
            if case.get("overflow"):
                fields["bench_overflow"] = True
            row["start_temps"] = temps()
            fields["bench_progress"] = progress(number, case["name"], row["start_temps"])
            answer = request(fields, timeout)
            row["answer"] = answer
            row["end_temps"] = temps()
            row["fails"] = errors(case, answer, setup)
            row["passed"] = not row["fails"]
            record["cases"].append(row)
            del record["running"]
            record["temps"] = list(sampler.samples)
            save(path, record)
            print(f"{'PASS' if row['passed'] else 'FAIL'} {row['name']} {'; '.join(row['fails'])}", flush=True)
    finally:
        sampler.done.set()
        sampler.join(timeout=1)
        record["temps"] = list(sampler.samples)


# Selects work from the persisted attempts. Quality failures complete a repeat; transport errors can retry once.
def run_campaign(campaign, state, timeout):
    old = [json.loads((campaign.parent / f).read_text()) for f in state["attempts"]]
    for r, filename in zip(old, state["attempts"]):
        if r["status"] == "running":
            r.update(status="interrupted", error="previous runner exited during this repeat")
            save(campaign.parent / filename, r)
    if state.get("serial"):
        os.environ["ANDROID_SERIAL"] = state["serial"]
    work = list(jobs(state["plan"]))
    for retry_pass in range(2):
        for index, (round_no, seed, profile) in enumerate(work):
            prior = [r for r in old if (r["round"], r["name"]) == (round_no, profile["name"])]
            if any(r["status"] == "complete" for r in prior) or len(prior) != retry_pass:
                continue
            if not prior and retry_pass:
                continue
            start = time.monotonic()
            path = allocate(campaign.parent, profile, seed)
            record = {"name": profile["name"], "profile": profile, "round": round_no, "seed": seed, "attempt": len(prior) + 1,
                      "suite": state["plan"]["suite"], "suite_version": VERSION, "suite_hash": state["suite_hash"],
                      "time": datetime.now().astimezone().isoformat(), "status": "running", "cases": []}
            save(path, record)
            state["attempts"].append(path.name)
            save(campaign, state)
            old.append(record)
            print(f"Round {round_no}, seed {seed}, {profile['name']}: {path.name}", flush=True)
            try:
                connect(state, campaign)
                if "stayon" not in state:
                    previous = adb("shell", "settings get global stay_on_while_plugged_in").strip()
                    if previous != "null" and not previous.isdigit():
                        raise RuntimeError("could not read the original stay-awake setting")
                    state["stayon"] = previous
                    save(campaign, state)
                run_attempt(path, state, campaign, profile, record, timeout,
                            {"profile": index % len(state["plan"]["profiles"]) + 1, "profiles": len(state["plan"]["profiles"])})
                record["status"] = "complete"
            except (Deadline, KeyboardInterrupt) as e:
                record.update(status="interrupted", error=str(e) or "operator interrupted")
                raise
            except (OSError, ValueError, RuntimeError, subprocess.SubprocessError, KeyError) as e:
                detail = getattr(e, "stderr", "") or str(e)
                where = f"{record['running']}: " if "running" in record else ""
                record.update(status="failed", error=where + detail.strip())
                print(f"Attempt failed: {record['error']}", flush=True)
            finally:
                record["elapsed_s"] = round(time.monotonic() - start, 2)
                save(path, record)
            first_round = [r for r in old if r["round"] == 1 and r["status"] == "complete"]
            if len(first_round) == len(state["plan"]["profiles"]) and "estimate_s" not in state:
                state["estimate_s"] = sum(r["elapsed_s"] for r in first_round)
                save(campaign, state)
                print(f"Estimated time per round: {state['estimate_s']/60:.1f} minutes", flush=True)
            morning_report(campaign, state)
    return sum(r["status"] == "complete" for r in old) == len(work)


# Restores the saved charging-screen preference and removes the debug-only quiet-mode latch.
def restore(campaign, state):
    if "stayon" not in state:
        return
    prior = state["stayon"]
    cmd = "settings delete global stay_on_while_plugged_in" if prior == "null" else f"settings put global stay_on_while_plugged_in {int(prior)}"
    for shell in [cmd, f"am start -W -n {APP}/.MainActivity --ez overnight false", f"am force-stop {APP}"]:
        subprocess.run([ADB, "shell", shell], check=True, capture_output=True, timeout=15)
    del state["stayon"]
    save(campaign, state)


# Converts a local stop time or hours budget to seconds once at launch.
def budget(args):
    if args.until:
        now = datetime.now().astimezone()
        clock = datetime.strptime(args.until, "%H:%M").time()
        stop = datetime.combine(now.date(), clock)
        if stop.timestamp() <= now.timestamp():
            stop += timedelta(days=1)
        return stop.timestamp() - now.timestamp()
    hours = args.hours if args.hours is not None else 8
    if not math.isfinite(hours) or hours <= 0:
        raise ValueError("hours must be positive and finite")
    return hours * 3600


# Opens the requested campaign, validates a resume and serializes access to the output folder.
def main():
    parser = argparse.ArgumentParser(description=__doc__ or "Run paired Hven benchmarks on a physical phone.")
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--plan", type=Path, help="JSON plan (default bench/plan.json)")
    source.add_argument("--resume", type=Path, help="existing night manifest to continue")
    source.add_argument("--report", type=Path, help="rebuild Markdown from saved measurements offline")
    parser.add_argument("--out", type=Path, help="output folder (default bench/reports)")
    parser.add_argument("--dry-run", action="store_true", help="show schedule and cases without a phone")
    stop = parser.add_mutually_exclusive_group()
    stop.add_argument("--until", help="stop at local HH:MM, tomorrow if needed")
    stop.add_argument("--hours", type=float, help="time budget from launch (default 8 hours)")
    parser.add_argument("--timeout", type=int, default=600, help="maximum seconds per answer (starting Hven has its own limit)")
    args = parser.parse_args()
    campaign_arg = args.resume or args.report
    campaign = campaign_arg.resolve() if campaign_arg else None
    plan_path = args.plan.resolve() if args.plan else ROOT / "bench/plan.json"
    directory = args.out.resolve() if args.out else ROOT / "bench/reports"
    os.chdir(ROOT)
    if args.timeout < 1 or (campaign and args.out):
        parser.error("timeout must be positive; resumed campaigns use the original output folder")
    state = json.loads(campaign.read_text()) if campaign else None
    plan = validate(state["plan"] if state else json.loads(plan_path.read_text()))
    seconds = budget(args)
    if args.dry_run:
        print(f"Suite {plan['suite']}, baseline {plan['profiles'][0]['name']}, {seconds/3600:.2f} h budget")
        for index, seed, profile in jobs(plan):
            print(f"Round {index}, seed {seed}: {json.dumps(profile)}")
        print("Cases: " + ", ".join(c["name"] for c in cases_for(plan["suite"])))
        return 0
    directory = campaign.parent if campaign else directory
    directory.mkdir(parents=True, exist_ok=True)
    with (directory / ".night.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise RuntimeError("another overnight runner owns this report folder") from None
        if campaign:
            state = json.loads(campaign.read_text())
        if args.report:
            morning_report(campaign, state)
            print(campaign.with_suffix(".md"))
            return 0
        fingerprint = suite_hash(plan["suite"])
        if state and state["suite_hash"] != fingerprint:
            raise ValueError("benchmark code/cases changed; start a new campaign")
        if not state:
            campaign = directory / f"night-{datetime.now():%Y%m%d-%H%M%S}-{uuid.uuid4().hex[:8]}.json"
            state = {"plan": plan, "suite_version": VERSION, "suite_hash": fingerprint, "attempts": [], "models": {}}
            save(campaign, state)
        print(f"Manifest: {campaign}", flush=True)
        signal.signal(signal.SIGALRM, expire)
        signal.setitimer(signal.ITIMER_REAL, seconds)
        ok = False
        try:
            ok = run_campaign(campaign, state, args.timeout)
        except (Deadline, KeyboardInterrupt) as e:
            print(str(e) or "Interrupted", flush=True)
        finally:
            signal.setitimer(signal.ITIMER_REAL, 0)
            try:
                restore(campaign, state)
            except (OSError, subprocess.SubprocessError) as e:
                ok = False
                print(f"Device cleanup pending: reconnect and --resume {campaign}. {e}", file=sys.stderr)
            morning_report(campaign, state)
        print(f"Report: {campaign.with_suffix('.md')}", flush=True)
        return 0 if ok else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as exc:
        sys.exit(str(exc))
