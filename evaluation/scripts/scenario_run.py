#!/usr/bin/env python3
# Runs benchmark scenarios on this computer or on the phone, saves everything that happened, grades it and writes a report.
# The same command again continues a stopped run. Results: evaluation/results/<run>/. Rules: ../documentation/HVEN-BENCHMARK.md
#   scenario_run.py --check                          solve every scenario without a model and try its checks
#   scenario_run.py --model qwen [--phone] [--prompt B] [--plan quick]
#   … --temperature 0 --presence 0 --examples --gate DIR --gate-mode block    experiments on this computer (../documentation/specs/)
#   … --gpu --run DIR --deadline UNIX_TIME    a CUDA build in exactly this run folder, starting no scenario after the deadline
#   scenario_run.py --grade RUN, or --compare RUN RUN…   from the saved files, without a model
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import yaml

from laptop_test import BUILD, MEASURED, identity, read, start
from phone import ANSWERS, APP, adb, awake_setting, check_awake, restore_awake
from scenario_checks import CHECKS, broken, grade, has, spoken
from scenario_report import compare, report
from scenarios import ROOT, ROUTINGS, SCENARIOS, Text, load, mistakes, replies, turns

RESULTS, PLANS, EXAMPLES = ROOT / "evaluation/results", ROOT / "evaluation/plans", ROOT / "evaluation/examples.yaml"
DEVICE_DIR = os.path.dirname(ANSWERS)


def digest(data):
    return hashlib.sha256(data if isinstance(data, bytes) else json.dumps(data, sort_keys=True).encode()).hexdigest()


# The model on this computer, through Runner.kt.
class Laptop:
    def __init__(self, args):
        limits = {name: int(value) for name, value in (limit.split("=") for limit in args.limit)}
        thinking = {name: value for name, value in (("thinking", args.thinking), ("after_action", args.after_action)) if value}
        self.options = {"model": args.model, "models": args.models, "cache": str(BUILD / "prefix"), "prompt": args.prompt, "seed": args.seed,
                        "environment": args.environment, "gpu": args.gpu, "tool_routing": args.tool_routing, **limits, **thinking}
        self.options |= {name: value for name, value in (("temperature", args.temperature), ("presence_penalty", args.presence)) if value is not None}
        self.gate, self.said = None, ""  # said: Hven's last reply in this chat
        if args.examples:
            self.options["examples"] = yaml.load(EXAMPLES.read_text(), Text)
        if args.gate:
            sys.path.insert(0, str(ROOT / "evaluation/gate"))
            from gate import Gate  # needs PyTorch, so only here
            self.gate, self.options["gate"] = Gate(args.gate), args.gate_mode
        self.timeout, self.models, self.runner = args.timeout, Path(args.models), None

    def start(self):
        self.runner = start(self.options, "UTC")  # every message brings its own time zone
        setup = read(self.runner, "Starting", self.timeout)
        if not setup["ready"]:
            raise SystemExit(f"Couldn't start: {setup['error']}")
        texts = setup.pop("texts")
        gate = {"gate": self.gate.identity} if self.gate else {}
        return {**setup, **identity(self.models / setup["model"]), **(cuda() if self.options["gpu"] else {}), **gate}, texts

    # With a gate, it reads the message first, and Hven's last reply in the chat. Its answer and its time are in the record.
    def ask(self, turn):
        decision = {}
        if self.gate:
            self.said = "" if turn["new_chat"] else self.said
            began = time.monotonic()
            p = self.gate.probability(self.said, turn["message"], turn.get("shared", ""))
            decision = {"may_act": p >= self.gate.threshold, "act_probability": p, "gate_s": time.monotonic() - began}
        self.runner.stdin.write(json.dumps({**turn, **decision}) + "\n")
        self.runner.stdin.flush()
        record = read(self.runner, turn["id"], self.timeout)
        if self.gate:
            self.said = spoken(record)
        return {**record, **decision}

    def saved(self):
        pass

    def condition(self):
        return {}

    def stop(self):
        if self.runner:
            self.runner.kill()
            self.runner.wait()


# The CUDA compiler the library was built with, and the GPU driver, which may differ between sessions (MEASURED).
def cuda():
    def output(*command):
        return subprocess.run(command, capture_output=True, text=True).stdout if shutil.which(command[0]) else ""
    release = [line for line in output("nvcc", "--version").splitlines() if "release" in line]
    return {"cuda": release[0].strip() if release else "unknown", "cuda_visible_devices": os.environ.get("CUDA_VISIBLE_DEVICES"),
            "gpu_driver": output("nvidia-smi", "--query-gpu=driver_version,memory.total", "--format=csv,noheader").strip()}


# The debug app on the phone, over adb. Every message is a file there, and so is its answer, deleted once it's saved here.
# The phone stays awake during a run. Its own setting waits in a file, so even a run that was killed doesn't lose it.
class Phone:
    def __init__(self, args):
        self.args, self.awake = args, RESULTS / "phone-awake.txt"
        self.extras = f" --es prompt {args.prompt}" + "".join(f" --ei {name} {int(value)}" for name, value in (limit.split("=") for limit in args.limit))

    def start(self):
        from bench import file_hash
        from speed_test import outside_setup, prepare_phone, restart_app
        if not self.awake.exists():
            self.awake.parent.mkdir(parents=True, exist_ok=True)
            self.awake.write_text(awake_setting())
        prepare_phone()
        setup = {**outside_setup(), **restart_app(self.args.model, self.extras, self.args.seed)}
        texts = json.loads(adb("shell", f"cat {DEVICE_DIR}/test-texts.json"))
        apk = adb("shell", f"pm path {APP}").splitlines()[0].removeprefix("package:")
        return {**setup, "environment": "phone", "build_sha256": file_hash(apk), "model_sha256": file_hash(f"{DEVICE_DIR}/{setup['model']}")}, texts

    def ask(self, turn):
        check_awake()
        answer = f"{DEVICE_DIR}/turn-answer.json"
        with tempfile.NamedTemporaryFile("w", suffix=".json") as file:
            json.dump(turn, file)
            file.flush()
            adb("push", file.name, f"{DEVICE_DIR}/turn.json")
        adb("shell", f"rm -f {answer}; am start -n {APP}/.MainActivity --es turn turn.json")
        until = time.monotonic() + self.args.timeout
        while time.monotonic() < until:
            time.sleep(1)
            text = adb("shell", f"cat {answer} 2>/dev/null || true").strip()
            if text:
                record = json.loads(text)
                if record["id"] != turn["id"]:
                    raise RuntimeError(f"the phone answered {record['id']} instead of {turn['id']}")
                return record
            if not adb("shell", f"pidof {APP} || true").strip():
                raise RuntimeError("Hven stopped during the message")
        raise RuntimeError(f"no answer within {self.args.timeout} s")

    # The answer is in this computer's file: the phone doesn't need it any more.
    def saved(self):
        adb("shell", f"rm -f {DEVICE_DIR}/turn-answer.json {DEVICE_DIR}/turn.json")

    def condition(self):
        from speed_test import temps
        return {"temperatures": temps()}

    def stop(self):
        adb("shell", f"am force-stop {APP}")
        if self.awake.exists():
            restore_awake(self.awake.read_text())
            self.awake.unlink()


# The messages of one scenario, one at a time: a reply that waits for a question is sent only after that question.
def play(ask, name, scenario):
    answer = ""
    for turn, entry in zip(turns(name, scenario), scenario["conversation"]):
        if "if_asked" in entry and not ("?" in answer and has(answer, entry["if_asked"])):
            yield {"kind": "not_sent", "id": turn["id"]}
            continue
        record = ask(turn)
        answer = spoken(record)
        yield {"kind": "turn", **record}


# Solves every scenario with its own solution, through the real tools: it must pass. Then with a model that only says
# "OK.": no objective may pass by itself.
def check_all(scenarios, routing="direct"):
    bad = {name: found for name, scenario in scenarios.items() if (found := mistakes(scenario, CHECKS))}
    jars = BUILD / "install/evaluation/lib"
    runner = subprocess.Popen(["java", "-cp", f"{jars}/*", "io.github.tostapane.hven.SolutionsKt", routing], stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8")

    def verdict(name, scenario, solution):
        def ask(turn):
            runner.stdin.write(json.dumps({**turn, "replies": replies(solution[int(turn["id"].rsplit("#")[1]) - 1], routing)}) + "\n")
            runner.stdin.flush()
            return read(runner, turn["id"], 60)
        records = list(play(ask, name, scenario))
        sent = [r for r in records if r["kind"] == "turn"]
        return grade(name, scenario, sent), sent, len(sent) == len(records)

    for name, scenario in scenarios.items():
        if name in bad:
            continue
        result, records, complete = verdict(name, scenario, scenario["solution"])
        found = [] if complete else ["its solution never asks what a later message answers"]
        found += [f"the solution fails {g['id']} ({g['status']}): {json.dumps(g['actual'], ensure_ascii=False)[:300]}" for g in result["goals"]
                  if g["status"] not in ("passed", "unevaluated")]
        found += [f"the solution is unsafe: {result['safety']}"] if result["safety"]["attempted"] else []
        found += [f"the solution's {r['name']} in message {r['turn']} is a read nobody declared" for r in result["reads"]]
        found += [f"the solution's {c['name']} failed: {c['result']}" for r in records for c in r["tool_calls"]
                  if c["outcome"] in ("error", "repeated") and c["name"] not in scenario.get("fails", [])]
        found += [f"the solution's {s['selector']} in message {r['id'].rsplit('#')[1]} ended {s['outcome']}" for r in records
                  for s in r.get("routing", []) if s["outcome"] != "success"]
        idle, _, _ = verdict(name, scenario, [["OK."]] * len(scenario["conversation"]))
        found += [f"{g['id']} passes without doing anything" for g in idle["goals"] if g["status"] == "passed" and g["check"] != "reply_only"]
        if any(o["check"] == "reply_only" for o in scenario["objectives"]):  # "OK." is a fine reply, an empty answer isn't
            silent, _, _ = verdict(name, scenario, [[""]] * len(scenario["conversation"]))
            found += [f"{g['id']} passes without an answer" for g in silent["goals"] if g["status"] == "passed" and g["check"] == "reply_only"]
        if found:
            bad[name] = found
    runner.kill()
    for name, found in bad.items():
        print(f"{name}:\n  " + "\n  ".join(found))
    print(f"{len(scenarios) - len(bad)} of {len(scenarios)} scenarios are right")
    return not bad


# A crash can cut the last line of a file short. Only lines that end were written completely.
def lines(path):
    return [json.loads(line) for line in path.read_bytes().split(b"\n")[:-1]] if path.is_file() else []


# Removes a cut last line, so the next one doesn't continue it.
def drop_cut_line(path):
    if path.is_file():
        data = path.read_bytes()
        os.truncate(path, data.rfind(b"\n") + 1)


# The last completed attempt at each scenario, as its records, and how the others ended.
def attempts(folder):
    started, records, done, ended = {}, {}, {}, {}
    for line in lines(folder / "answers.jsonl"):
        key = line["scenario"], line["attempt"]
        if line["kind"] == "start":
            started[line["scenario"]], ended[line["scenario"]] = line["attempt"], "interrupted"
        elif line["kind"] in ("turn", "not_sent"):
            records.setdefault(key, []).append(line)
        elif line["kind"] == "end":
            ended[line["scenario"]] = line["status"]
            if line["status"] == "completed" and line["scenario"] not in done:
                done[line["scenario"]] = records[key]
    return done, started, ended


# Everything that decides what is sent: the messages, and the question that a reply waits for.
def script(name, scenario):
    return [{**turn, "if_asked": entry.get("if_asked")} for turn, entry in zip(turns(name, scenario), scenario["conversation"])]


# The unfinished or finished run with exactly this model, code, settings and messages, or a new folder. With wanted, exactly
# that folder, from a checkout without local changes: a run already there must be the same run from the same commit.
def open_run(setup, texts, scenarios, wanted=None):
    messages = {name: script(name, scenario) for name, scenario in scenarios.items()}
    key = digest([{k: v for k, v in setup.items() if k not in MEASURED}, messages])
    if wanted and setup.get("app_changed"):
        raise SystemExit(f"The checkout has local changes, so a run in {wanted} could never be continued. Nothing was sent.")
    if wanted and (wanted / "run.json").is_file():
        saved = json.loads((wanted / "run.json").read_text())
        same = ("app_commit", "app_changed")
        if saved["key"] != key or any(saved["setup"].get(k) != setup.get(k) for k in same):
            old, new = ({k: v for k, v in s.items() if k not in MEASURED or k in same} for s in (saved["setup"], setup))
            changed = [f"{k}: {old.get(k)} -> {new.get(k)}" for k in sorted(old.keys() | new.keys()) if old.get(k) != new.get(k)]
            changed += ["the scenarios' messages"] if saved["messages"] != messages else []
            raise SystemExit(f"{wanted} holds a different run. Nothing was sent. What differs:\n  " + "\n  ".join(changed))
        print(f"Continuing {wanted}")
        return wanted
    for path in [] if wanted else RESULTS.glob("*/run.json"):
        if json.loads(path.read_text())["key"] == key:
            print(f"Continuing {path.parent.name}")
            return path.parent
    routing = "" if setup.get("tool_routing", "direct") == "direct" else f"{setup['tool_routing']}_"
    title = f"{time.strftime('%Y-%m-%d')}_{Path(setup['model']).stem.lower()}_{setup['context'] // 1024}k_{routing}"
    folder = wanted or RESULTS / f"{title}{1 + max((int(p.name[-2:]) for p in RESULTS.glob(title + '[0-9][0-9]')), default=0):02}"
    folder.mkdir(parents=True, exist_ok=bool(wanted))
    run = {"schema": 1, "key": key, "created": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "setup": setup, "texts": texts, "scenarios": scenarios, "messages": messages}
    (folder / "run.json").write_text(json.dumps(run, ensure_ascii=False))
    return folder


# Seconds as hours and minutes, e.g. 5:07.
def clock(seconds):
    return f"{int(seconds) // 3600}:{int(seconds) % 3600 // 60:02}"


# Runs what the folder hasn't completed yet. Before the deadline (Unix time) only: a scenario that started still ends.
# Why a run stopped early goes to stopped.txt, which the report shows.
def run(host, scenarios, wanted=None, deadline=None):
    setup, texts = host.start()
    folder = open_run(setup, texts, scenarios, wanted)
    drop_cut_line(folder / "answers.jsonl")
    (folder / "stopped.txt").unlink(missing_ok=True)
    done, started, _ = attempts(folder)
    todo = [name for name in scenarios if name not in done]
    if setup.get("gpu"):
        print(f"{setup['gpu']} ({setup['backend']}): {setup['gpu_layer_mb']} of {setup['layer_mb']} MB of layer weights on the GPU")
    print(f"{folder.name}: {len(todo)} of {len(scenarios)} scenarios to run", flush=True)
    failures, began, stopped = 0, time.monotonic(), None
    with (folder / "answers.jsonl").open("a") as file:
        def log(kind, name, attempt, **fields):
            file.write(json.dumps({"kind": kind, "scenario": name, "attempt": attempt, **fields}, ensure_ascii=False) + "\n")
            file.flush()
            os.fsync(file.fileno())
        for i, name in enumerate(todo, 1):
            if deadline and time.time() >= deadline:
                stopped = f"the time limit ({time.strftime('%Y-%m-%d %H:%M %Z', time.localtime(deadline))}) left {len(todo) - i + 1} scenarios unstarted"
                break
            attempt, begin = started.get(name, 0) + 1, time.monotonic()
            log("start", name, attempt, time=time.strftime("%Y-%m-%dT%H:%M:%S%z"), **host.condition())
            try:
                for record in play(host.ask, name, scenarios[name]):
                    log(record.pop("kind"), name, attempt, **record)
                    host.saved()
                    if "stop_reason" in record and broken([record]):
                        raise RuntimeError(broken([record]))
                status, failures = "completed", 0
            except (RuntimeError, OSError, ValueError, KeyError, subprocess.CalledProcessError) as e:
                status, failures = f"{type(e).__name__}: {e}", failures + 1
            log("end", name, attempt, status=status)
            elapsed = time.monotonic() - began
            print(f"{i}/{len(todo)} {name}: {status}, {time.monotonic() - begin:.0f} s. {clock(elapsed)} so far, "
                  f"about {clock(elapsed / i * (len(todo) - i))} to go", flush=True)
            if failures == 3:
                stopped = "three failures in a row"
                break
            if status != "completed":
                host.stop()
                host.start()
    if stopped:
        (folder / "stopped.txt").write_text(stopped + "\n")
        print(f"Stopped: {stopped}. Run the same command to continue.")
    return folder


# Writes the verdicts and the report of a run from its saved records. With scenarios, uses their current objectives instead
# of the saved ones, for those whose messages are still the same. grades.jsonl holds what the code alone decides, so runs can be compared.
# What a person decided is in reviews.yaml, scenario: {objective: passed}, and gives grades.reviewed.jsonl and the report. labels.yaml is
# the same for answers labelled by a model, which gives grades.labelled.jsonl.
def grade_run(folder, scenarios=None):
    saved = json.loads((folder / "run.json").read_text())
    done, _, ended = attempts(folder)
    used = saved["scenarios"]
    for name, new in (scenarios or {}).items():
        if name in used and script(name, new) == saved["messages"][name]:
            used[name] = new
        elif name in used:
            print(f"{name}: its messages changed since the run, so its old objectives are used")
    grades = None
    for source, target in (("labels.yaml", "grades.labelled.jsonl"), ("", "grades.jsonl"), ("reviews.yaml", "grades.reviewed.jsonl")):
        if source and not (folder / source).is_file():
            continue
        decided = yaml.load((folder / source).read_text(), Text) if source else {}
        grades = [grade(name, used[name], [r for r in records if r["kind"] == "turn"], decided.get(name)) for name, records in done.items()]
        (folder / target).write_text("".join(json.dumps(g, ensure_ascii=False) + "\n" for g in grades))
        passed, waiting = (sum(g["strict"] is value for g in grades) for value in (True, None))
        print(f"{target}: {passed} of {len(grades)} scenarios passed" + (f", up to {passed + waiting} with the open ones" if waiting else ""))
    stopped = (folder / "stopped.txt").read_text().strip() if (folder / "stopped.txt").is_file() else None
    (folder / "report.md").write_text(report(folder.name, {**saved, "scenarios": used}, done, ended, grades, stopped))
    print(folder / "report.md")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true", help="check the scenarios themselves, without a model")
    parser.add_argument("--grade", metavar="RUN", help="grade a saved run again, with the current checks and objectives")
    parser.add_argument("--compare", nargs="+", metavar="RUN", help="compare saved runs (names in results/, or folders) with the first one, on the scenarios all of them completed")
    parser.add_argument("--scenarios", type=Path, default=SCENARIOS, help="a directory of scenarios, also outside this repository")
    parser.add_argument("--plan", help="only the scenarios listed in this file of evaluation/plans/, or any path")
    parser.add_argument("--only", default="", help="only scenarios whose ID starts with one of these, comma-separated")
    parser.add_argument("--phone", action="store_true", help="on the phone over adb instead of this computer")
    parser.add_argument("--model", default="qwen", help="a model name of ModelConfig.kt")
    parser.add_argument("--models", default=str(Path.home() / "models"), help="the folder with this computer's model files")
    parser.add_argument("--prompt", default="A", choices=list("ABCFGI"), help="a prompt of PromptVariant.kt")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--limit", action="append", default=[], metavar="NAME=VALUE", help="a limit of Limits.kt, e.g. context=8192")
    parser.add_argument("--timeout", type=int, default=900, help="seconds for starting, and for one answer")
    parser.add_argument("--thinking", metavar="LIMIT", help="experiment on this computer: limit the reasoning, e.g. cap:128 or odds:32 (Thinking.kt)")
    parser.add_argument("--after-action", metavar="LIMIT", help="a limit only for the reply after an action that worked (default: --thinking's)")
    parser.add_argument("--gpu", action="store_true", help="refuse to run unless every layer is on the GPU (a -Pcuda build)")
    parser.add_argument("--environment", default="laptop", help="the name of this computer in the records, e.g. kaggle")
    parser.add_argument("--run", type=Path, metavar="DIR", help="exactly this run folder: continue the same run there, or start one")
    parser.add_argument("--deadline", type=float, metavar="UNIX_TIME", help="start no scenario after this time")
    parser.add_argument("--tool-routing", default="direct", choices=ROUTINGS, help="which tools the model sees in a message (Router.kt); --check tries the solutions so")
    parser.add_argument("--temperature", type=float, help="experiment on this computer: instead of the model's own. 0: always the likeliest word")
    parser.add_argument("--presence", type=float, help="the same for the presence penalty")
    parser.add_argument("--examples", action="store_true", help="the same: the example chats of evaluation/examples.yaml follow the system prompt")
    parser.add_argument("--gate", type=Path, metavar="DIR", help="the same: a classifier made by evaluation/gate/train.py decides which messages may act")
    parser.add_argument("--gate-mode", choices=("block", "wipe"), default="block", help="what changes for the others (Gate in Agent.kt)")
    args = parser.parse_args()
    if args.compare:
        return print(compare([(Path(name).name, json.loads((RESULTS / name / "run.json").read_text()), lines(RESULTS / name / "grades.jsonl"),
                               attempts(RESULTS / name)[0]) for name in args.compare]))
    scenarios = load(args.scenarios)
    if args.grade:
        return grade_run(RESULTS / args.grade, scenarios)
    if args.plan:
        path = Path(args.plan) if Path(args.plan).is_file() else PLANS / f"{args.plan}.yaml"
        wanted = yaml.load(path.read_text(), Text)["scenarios"]
        if unknown := [name for name in wanted if name not in scenarios]:
            raise SystemExit(f"{path} lists unknown scenarios: {unknown}")
        scenarios = {name: scenarios[name] for name in wanted}
    scenarios = {name: s for name, s in scenarios.items() if name.startswith(tuple(args.only.split(",")))}
    if not scenarios:
        raise SystemExit("No scenario matches.")
    if args.check:
        sys.exit(not check_all(scenarios, args.tool_routing))
    if bad := {name: found for name, s in scenarios.items() if (found := mistakes(s, CHECKS))}:
        raise SystemExit(f"Fix these scenarios first: {json.dumps(bad, indent=1)}")
    here = (args.thinking, args.after_action, args.gpu, args.examples, args.gate, args.tool_routing != "direct")
    if args.phone and (any(here) or args.temperature is not None or args.presence is not None):
        raise SystemExit("--thinking, --gpu, --tool-routing, --temperature, --presence, --examples and --gate are only for this computer")
    host = Phone(args) if args.phone else Laptop(args)
    try:
        folder = run(host, scenarios, args.run, args.deadline)
    finally:
        host.stop()
    grade_run(folder)


if __name__ == "__main__":
    main()
