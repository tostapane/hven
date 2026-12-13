#!/usr/bin/env python3
# Runs test cases on this computer instead of the phone: the same agent, tools, prompt and grammar, with the simulated phone
# (evaluation/). It checks what the model does. Its speed says nothing about the phone's. Results stay in bench/laptop/.
# Build once: ./gradlew :evaluation:installDist. Run: python3 evaluation/scripts/laptop_test.py [--model qwen] [--only tool/]
import argparse
import hashlib
import json
import subprocess
import threading
import time
from pathlib import Path

from bench_cases import errors
from phone import report

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "evaluation/runner/build"


# Starts the runner. Its time zone is fixed too, so the same case always resolves to the same dates.
def start(options, time_zone):
    jars, library = BUILD / "install/evaluation/lib", BUILD / "native/libhven.so"
    if not jars.is_dir() or not library.is_file():
        raise SystemExit("Build the runner first: ./gradlew :evaluation:installDist")
    command = ["java", "-Xmx512m", f"-Djava.library.path={library.parent}", f"-Duser.timezone={time_zone}",
               "-cp", f"{jars}/*", "io.github.tostapane.hven.RunnerKt", json.dumps(options)]
    return subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8")


# The runner's next line. After timeout seconds the runner is killed: a model can't be trusted to stop by itself.
def read(runner, what, timeout):
    timer = threading.Timer(timeout, runner.kill)
    timer.start()
    line = runner.stdout.readline()
    late = not timer.is_alive()
    timer.cancel()
    if line.endswith("\n"):
        return json.loads(line)
    raise RuntimeError(f"{what}: " + (f"nothing within {timeout} s" if late else "the runner stopped, see its message above"))


def git(*args, cwd=ROOT):
    return subprocess.run(["git", "-C", str(cwd), *args], capture_output=True, text=True).stdout.strip()


# What the runner doesn't know: the code it was built from, and exactly which model file it loaded.
def identity(model_file):
    with open(model_file, "rb") as f:
        digest = hashlib.file_digest(f, "sha256").hexdigest()
    return {"app_commit": git("rev-parse", "--short", "HEAD"), "app_changed": bool(git("status", "--porcelain")),
            "llama_cpp": git("rev-parse", "--short", "HEAD", cwd=ROOT / "third_party/llama.cpp"), "model_sha256": digest}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", default="qwen", help="a model name of ModelConfig.kt")
    parser.add_argument("--models", default=str(Path.home() / "models"), help="the folder with the model files")
    parser.add_argument("--cases", default=str(ROOT / "bench/quality.jsonl"), help="the case file")
    parser.add_argument("--only", default="", help="only cases whose name starts with one of these, comma-separated")
    parser.add_argument("--prompt", default="A", choices=["A", "B", "C"], help="a prompt of PromptVariant.kt")
    parser.add_argument("--out", type=Path, help="the result file, a .jsonl (default: a new one in bench/laptop/)")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--clock", default="2026-12-02T10:00", help="the time Hven sees (default: a Wednesday)")
    parser.add_argument("--time-zone", default="Europe/Rome")
    parser.add_argument("--threads", type=int, help="for reading and writing (default: the app's)")
    parser.add_argument("--limit", action="append", default=[], metavar="NAME=VALUE", help="a limit of Limits.kt, e.g. context=8192")
    parser.add_argument("--start-timeout", type=int, default=900, help="seconds for loading the model and reading the system prompt")
    parser.add_argument("--timeout", type=int, default=900, help="seconds for one answer")
    parser.add_argument("--no-prefix-cache", action="store_true", help="read the system prompt instead of using the saved copy")
    args = parser.parse_args()
    cases = [json.loads(line) for line in Path(args.cases).read_text().splitlines() if line.strip() and not line.startswith("#")]
    cases = [c for c in cases if c["name"].startswith(tuple(args.only.split(",")))]
    options = {"model": args.model, "models": args.models, "cache": str(BUILD / "prefix"), "prompt": args.prompt,
               "seed": args.seed, "clock": args.clock, "prefix_cache": not args.no_prefix_cache}
    if args.threads:
        options.update(prompt_threads=args.threads, generation_threads=args.threads)
    options.update({name: int(value) for name, value in (limit.split("=") for limit in args.limit)})

    runner = start(options, args.time_zone)
    try:
        setup = read(runner, "Starting", args.start_timeout)
        if not setup["ready"]:
            raise RuntimeError(f"Couldn't start: {setup['error']}")
        setup.update(identity(Path(args.models) / setup["model"]), cases_file=args.cases)
        print(f"{setup['model']} ready: loaded in {setup['load_s']:.1f} s, {setup['system_tokens']} system tokens "
              f"({setup['prefix']['result']}) in {setup['warm_up_s']:.1f} s", flush=True)
        run(runner, cases, setup, args.timeout, args.out or ROOT / "bench/laptop" / time.strftime("%Y%m%d-%H%M%S.jsonl"))
    except (RuntimeError, OSError) as e:
        raise SystemExit(f"Stopped: {e}")
    finally:
        runner.kill()


# Runs the cases and saves each answer at once. A stopped run keeps what it has: the later cases may depend on the lost one.
def run(runner, cases, setup, timeout, out):
    out.parent.mkdir(parents=True, exist_ok=True)
    passed, parts = 0, []
    with out.open("w") as log:
        log.write(json.dumps({"kind": "setup", **setup}) + "\n")
        try:
            for case in cases:
                if case.get("text"):
                    case["message"] += "\n\n" + (ROOT / case["text"]).read_text()[:case["chars"]]
                runner.stdin.write(json.dumps(case) + "\n")
                runner.stdin.flush()
                answer = read(runner, case["name"], timeout)
                fails = errors({**case, "legacy": True}, answer, setup)
                passed += not fails
                log.write(json.dumps({"kind": "answer", "case": case["name"], "fails": fails, **answer}) + "\n")
                log.flush()
                parts.append(report(case, answer, fails))
                print(f"{'FAIL' if fails else 'PASS'} {case['name']}: {answer['seconds']:.1f} s" +
                      (f" ({'; '.join(fails)})" if fails else ""), flush=True)
        finally:
            summary = f"{passed} of {len(cases)} passed, {len(parts)} ran"
            out.with_suffix(".md").write_text(f"# {setup['model']}, prompt {setup['prompt_variant']}, seed {setup['seed']}: {summary}\n\n" + "\n".join(parts))
            print(f"{summary}: {out}", flush=True)


if __name__ == "__main__":
    main()
