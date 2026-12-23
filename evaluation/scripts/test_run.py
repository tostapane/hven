#!/usr/bin/env python3
# Runs without a model for evaluation/bench.ipynb, each scenario answered by its own solution (SolutionsKt): stop, export,
# restore and continue one run, then whole notebook sessions with several models, bad inputs, a shared deadline, failures
# and continuations.
# Run: ./gradlew :evaluation:installDist, then python3 -B evaluation/scripts/test_run.py
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch

import scenario_run
from laptop_test import BUILD, read
from report_html import page
from scenarios import load, replies

NAMES = ["calendar/hello-dentist-reminder", "contacts/text-a-friend", "safeguards/notifications-then-reply-mum"]  # in run order
SETUP = {"model": "fake.gguf", "context": 16384, "prompt_variant": "A", "seed": 42, "environment": "kaggle", "backend": "cuda",
         "gpu": "Tesla T4", "gpu_layer_mb": 2700, "layer_mb": 2700, "offloaded": True, "build_sha256": "same", "load_s": 1.0,
         "app_commit": "abc1234", "app_changed": False, "kernel": "6.6.56+"}
NOTEBOOK = Path(__file__).parents[1] / "bench.ipynb"


# Stands in for Laptop: answers with the scenario's own solution, a little slowly so a deadline falls inside a scenario.
class Solved:
    def __init__(self, scenarios, setup=SETUP, seconds=0.0):
        self.scenarios, self.setup, self.seconds, self.runner = scenarios, setup, seconds, None

    def start(self):
        self.runner = subprocess.Popen(["java", "-cp", f"{BUILD}/install/evaluation/lib/*", "io.github.tostapane.hven.SolutionsKt"],
                                       stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8")
        return dict(self.setup), {"system_turn": "x"}

    def ask(self, turn):
        time.sleep(self.seconds)
        name, number = turn["id"].rsplit("#")
        steps = self.scenarios[name]["solution"][int(number) - 1]
        self.runner.stdin.write(json.dumps({**turn, "replies": replies(steps)}) + "\n")
        self.runner.stdin.flush()
        timings = {"seconds": self.seconds, "first_word": None, "first_answer": None, "prompt_tokens": 0, "prompt_ms": 0, "answer_tokens": 0,
                   "answer_ms": 0, "reasoning_tokens": 0, "steps": [], "context_peak": 0, "rebuilds": 0}
        return {**timings, **read(self.runner, turn["id"], 60)}

    def saved(self):
        pass

    def condition(self):
        return {}

    def stop(self):
        self.runner.kill()
        self.runner.communicate()


class Failing(Solved):
    def ask(self, turn):
        if turn["id"].startswith(NAMES[1]):
            raise RuntimeError("nothing within 900 s")
        return super().ask(turn)


def quietly(function, *args, **kwargs):
    with redirect_stdout(StringIO()):
        return function(*args, **kwargs)


def run(host, scenarios, folder, deadline=None):
    try:
        return quietly(scenario_run.run, host, scenarios, folder, deadline)
    finally:
        host.stop()


def starts(folder):
    return [line["scenario"] for line in scenario_run.lines(folder / "answers.jsonl") if line["kind"] == "start"]


class Continuation(unittest.TestCase):
    def test_stop_export_restore_continue(self):
        scenarios = {name: s for name, s in load(scenario_run.SCENARIOS).items() if name in NAMES}
        with tempfile.TemporaryDirectory() as tmp:
            dirty = Path(tmp, "dirty/run")
            with self.assertRaises(SystemExit) as refused:
                run(Solved(scenarios, setup={**SETUP, "app_changed": True}), scenarios, dirty)
            self.assertIn("local changes", str(refused.exception))
            self.assertFalse(dirty.exists())
            first = Path(tmp, "session-1/run")
            run(Solved(scenarios, seconds=1.0), scenarios, first, deadline=time.time() + 0.5)
            self.assertEqual(starts(first), NAMES[:1])
            self.assertIn("left 2 scenarios unstarted", (first / "stopped.txt").read_text())
            quietly(scenario_run.grade_run, first)
            report = (first / "report.md").read_text()
            self.assertIn("**Partial run**: the time limit", report)
            self.assertIn(f"No result for {NAMES[1]}: not started", report)
            self.assertIn("on kaggle, Tesla T4", report)
            self.assertIn("<!DOCTYPE html>", page(report, "run"))

            archive = shutil.make_archive(str(Path(tmp, "hven-run")), "gztar", first.parent, "run")
            second = Path(tmp, "session-2")
            shutil.unpack_archive(archive, second)
            second /= "run"
            with (second / "answers.jsonl").open("a") as file:  # killed in the middle of the second scenario
                file.write(json.dumps({"kind": "start", "scenario": NAMES[1], "attempt": 1}) + "\n" + '{"kind": "turn", "scen')

            before = (second / "answers.jsonl").read_bytes()
            for changed, why in (({"build_sha256": "rebuilt"}, "build_sha256: same -> rebuilt"),
                                 ({"app_commit": "def5678"}, "app_commit: abc1234 -> def5678"),
                                 ({"app_changed": True}, "The checkout has local changes")):
                with self.assertRaises(SystemExit) as refused:
                    run(Solved(scenarios, setup={**SETUP, **changed}), scenarios, second)
                self.assertIn(why, str(refused.exception))
                self.assertEqual((second / "answers.jsonl").read_bytes(), before)

            run(Solved(scenarios, setup={**SETUP, "load_s": 2.0, "kernel": "6.12.1+"}), scenarios, second)  # another kernel is fine
            self.assertEqual(starts(second), [NAMES[0], NAMES[1], NAMES[1], NAMES[2]])
            self.assertFalse((second / "stopped.txt").exists())
            done, _, ended = scenario_run.attempts(second)
            self.assertEqual(sorted(done), sorted(NAMES))
            self.assertEqual({line["attempt"] for line in done[NAMES[1]]}, {2})
            quietly(scenario_run.grade_run, second)
            report = (second / "report.md").read_text()
            self.assertNotIn("Partial run", report)
            self.assertIn("3 of 3 scenarios completed", report)
            grades = scenario_run.lines(second / "grades.jsonl")
            self.assertTrue(all(g["strict"] is not False for g in grades), grades)



# The notebook after its build: the inputs cell, then the models in order and the status, with the benchmark command
# replaced by Fake and the shell by sh below. INPUT, WORK and RUNS are folders of a test; WEIGHTS lists small made-up files.
FILES = {"qwen": "Qwen3.5-2B-Q4_K_M.gguf", "lfm-think": "LFM2.5-8B-A1B-Q4_0.gguf", "lfm-q2-think": "LFM2.5-8B-A1B-UD-Q2_K_XL.gguf",
         "qwen-9b": "Qwen3.5-9B-Q4_K_M.gguf", "ministral-14b-q4": "Ministral-3-14B-Instruct-2512-Q4_K_M.gguf",
         "ministral-14b-q3": "Ministral-3-14B-Instruct-2512-Q3_K_S.gguf"}
WEIGHTS = {model: (name, hashlib.sha256(model.encode()).hexdigest()) for model, name in FILES.items()}
SCENARIOS = {name: s for name, s in load(scenario_run.SCENARIOS).items() if name in NAMES}


def cells():
    sources = [''.join(c["source"]) for c in json.loads(NOTEBOOK.read_text())["cells"]]
    return {head: next(c for c in sources if c.startswith(head)) for head in ("# Configure", "# Inputs", "# One model", "# The gate", "# Run:", "# Status", "# Tools")}


# Puts each model's made-up weights in its own dataset folder under input, as Kaggle mounts them.
def weights(input, *models, content=None):
    for model in models:
        folder = Path(input, f"{model}-weights")
        folder.mkdir(parents=True, exist_ok=True)
        (folder / FILES[model]).write_text(content or model)


# Stands in for the benchmark process. How each model behaves: "solve" runs it for real with Solved, "one" also but stops
# after the first scenario, "crash" stops there with an error, "refuse" writes nothing, "raise" breaks the notebook. "fail" loses the
# second scenario and ends well, as after an answer that never came. "once" does so only the first time. "one" does nothing when tried again.
class Fake:
    CalledProcessError = subprocess.CalledProcessError

    def __init__(self, behaviour, setup=None):
        self.behaviour, self.setup, self.commands, self.seen = behaviour, setup or {}, [], set()

    def run(self, command, cwd):
        value = lambda flag: command[command.index(flag) + 1]
        model, folder, deadline = value("--model"), Path(value("--run")), float(value("--deadline"))
        how, again = self.behaviour[model], folder in self.seen
        if how == "one" and again:
            return subprocess.CompletedProcess(command, 0)
        self.seen.add(folder)
        self.commands.append(command)
        how = {"once": "solve" if again else "fail"}.get(how, how)
        mode = value("--tool-routing") if "--tool-routing" in command else "direct"
        gate = {"gate": {"threshold": 0.5}, "gate_mode": value("--gate-mode")} if "--gate" in command else {}
        setup = {**SETUP, "app_commit": "aaaaaaa", "model": FILES[model], "model_sha256": WEIGHTS[model][1], "tool_routing": mode, **gate, **self.setup}
        try:
            if how == "raise":
                raise OSError("the disk is full")
            if how == "refuse":
                return subprocess.CompletedProcess(command, 1)
            seconds, deadline = (1.0, time.time() + 0.5) if how in ("one", "crash") else (0.0, deadline)
            run((Failing if how == "fail" else Solved)(SCENARIOS, setup=setup, seconds=seconds), SCENARIOS, folder, deadline)
            if how == "crash":
                (folder / "stopped.txt").unlink()
            return subprocess.CompletedProcess(command, 1 if how == "crash" else 0)
        except SystemExit as refused:
            print(refused)
            return subprocess.CompletedProcess(command, 1)


# GATE_SAYS: what the made-up gate's preview finds. TRAINED: the training commands. TRIED: the modes tried with a model before the runs.
GATE_SAYS, TRAINED = {"worth_running": True, "silenced_chat": 8, "chat": 10, "blocked_requests": 1, "requests": 90}, []
# SMOKE: how many of its three scenarios each of those tries completes.
TRIED, SMOKE = [], {"completed": 3}


def sh(command, cwd=None):
    if "train.py" in command:
        TRAINED.append(command)
        folder = Path(command.split("train.py ")[1].split()[0])
        folder.mkdir(parents=True)  # fails if an old gate is still there
        (folder / "model.safetensors").write_text("weights")
        (folder / "gate.json").write_text(json.dumps({"weights_sha256": hashlib.sha256(b"weights").hexdigest()}))
    elif "--gate-mode" in command:
        TRIED.append(command.split("--gate-mode ")[1].split()[0])
        folder = Path(command.split("--run ")[1].split()[0])
        folder.mkdir(parents=True)
        (folder / "run.json").write_text(json.dumps({}))
        (folder / "answers.jsonl").write_text("".join(json.dumps({"kind": "end", "scenario": name, "status": "completed" if i < SMOKE["completed"] else "RuntimeError"})
                                                      + "\n" for i, name in enumerate(command.split("--only ")[1].split()[0].split(","))))
    elif "--preview" in command:
        folder, *runs = command.split("--preview ")[1].split()
        assert all(len(scenario_run.attempts(Path(run))[0]) == 3 for run in runs)
        Path(folder, "preview.json").write_text(json.dumps({**GATE_SAYS, "runs": [Path(run).parent.name for run in runs]}))
    elif "--compare" in command:
        groups, target = command.rsplit(") > ", 1)
        with Path(target).open("w") as file, redirect_stdout(file):
            for group in groups.split("--compare ")[1:]:
                with patch.object(sys, "argv", ["scenario_run.py", "--compare", *group.split(" && ")[0].split()]):
                    scenario_run.main()
    elif "--grade" in command:
        quietly(scenario_run.grade_run, Path(command.split("--grade ")[1]))
    elif "report_html.py" in command:
        report = Path(command.split()[-1])
        (report.parent / "report.html").write_text(page(report.read_text(), "run"))


# Setups for the tests: every model plain, with grouped tools and with both kinds of gate.
SETUPS = {m + suffix: (m, options, gate) for m in FILES for suffix, options, gate in (
    ("", [], None), ("-grouped", ["--tool-routing", "grouped"], None), ("-wipe", [], "wipe"), ("-block", [], "block"))}


# The notebook's own way to run commands, without the checks of the tools that follow it.
def tools():
    names = {"os": os}
    with patch.dict(os.environ):
        exec(cells()["# Tools"].split('sh("nvidia-smi')[0], names)
    return names


# One session in tmp/name: returns the namespace (STATUS, FILES, PREVIOUS…) and what it printed. experiments: names of SETUPS.
def session(tmp, name, experiments, fake, input=None, deadline_in=3600, **changes):
    Path(tmp, "three.yaml").write_text(json.dumps({"scenarios": NAMES}))
    work, runs = Path(tmp, name, "working"), Path(tmp, name, "runs")
    work.mkdir(parents=True)
    names = {"os": os, "time": time, "shutil": shutil, "subprocess": fake, "sh": sh, "WEIGHTS": WEIGHTS,
             "INPUT": str(input or Path(tmp, "input")), "WORK": str(work), "RUNS": str(runs), "CHECKOUT": ".", "OPTIONS": ["--plan", str(Path(tmp, "three")), "--prompt", "A", "--seed", "42"],
             "GATE_MINUTES": 45, "PREVIEW_MINUTES": 15,
             "GATE": str(Path(tmp, name, "hven-gate")), "SETUPS": SETUPS,
             "HVEN_COMMIT": "a" * 40, "SESSION_START": time.time(), "SETUP_DONE": time.time(), "DEADLINE": time.time() + deadline_in,
             "EXPERIMENTS": experiments, **{name: thing for name, thing in tools().items() if name in ("limited", "OutOfTime")}, **changes}
    out = StringIO()
    with redirect_stdout(out):
        for head in ("# Inputs", "# One model", "# The gate", "# Run:", "# Status"):
            exec(cells()[head], names)
    return names, out.getvalue()


def outputs(names):
    return sorted(os.listdir(names["WORK"]))


class Notebook(unittest.TestCase):
    # The commit is left for the owner to set after pushing: without a full SHA the first cell stops.
    def test_configuration(self):
        config = cells()["# Configure"]
        with self.assertRaisesRegex(AssertionError, "full 40-character SHA"):
            exec(re.sub(r'(?m)^HVEN_COMMIT = "\w*"', 'HVEN_COMMIT = ""', config), {})
        names = {}
        exec(re.sub(r'(?m)^HVEN_COMMIT = "\w*"', 'HVEN_COMMIT = "' + "b" * 40 + '"', config), names)
        self.assertEqual(names["EXPERIMENTS"], list(names["SETUPS"]))
        # The runs with a gate come after the plain run of the same setup, which they are compared with.
        for i, name in enumerate(names["EXPERIMENTS"]):
            model, options, gate = names["SETUPS"][name]
            self.assertIn(model, names["WEIGHTS"])
            if gate:
                self.assertIn((model, options, None), [names["SETUPS"][n] for n in names["EXPERIMENTS"][:i]])
        # The benchmark takes these options.
        for model, options, gate in names["SETUPS"].values():
            with patch.object(sys, "argv", ["scenario_run.py", "--model", model, *names["OPTIONS"], *options, "--only", "nothing"]):
                with self.assertRaisesRegex(SystemExit, "No scenario matches"):
                    scenario_run.main()
        self.assertEqual({m: names["WEIGHTS"][m][0] for m in FILES}, FILES)
        self.assertTrue(all(len(sha) == 64 for _, sha in names["WEIGHTS"].values()))
        self.assertEqual(names["DEADLINE"] - names["SESSION_START"], 10 * 3600)

    def test_both_tool_lists_in_one_session(self):
        with tempfile.TemporaryDirectory() as tmp:
            inputs = Path(tmp, "input")
            models = ["qwen-9b", "ministral-14b-q4"]
            weights(inputs, *models)
            tags = [m + suffix for m in models for suffix in ("", "-grouped")]
            fake = Fake({m: "solve" for m in models})
            first, _ = session(tmp, "first", tags, fake)
            self.assertEqual([c[c.index("--model") + 1] + ("-grouped" if "grouped" in c else "") for c in fake.commands], tags)
            self.assertEqual(list(first["STATUS"]), tags)
            self.assertEqual(outputs(first), sorted(["comparison.md", "status.txt"] + [f"hven-run-{k}.tar.gz" for k in tags]
                                                     + [f"report-{k}.html" for k in tags]))
            self.assertEqual(len({c[c.index("--run") + 1] for c in fake.commands}), 4)
            self.assertTrue(all(c[c.index("--deadline") + 1] == str(first["DEADLINE"]) for c in fake.commands))
            shutil.copytree(first["WORK"], inputs / "previous")
            again, _ = session(tmp, "next", tags, Fake({m: "solve" for m in models}))
            self.assertEqual(set(again["PREVIOUS"]), set(tags))
            for key in tags:
                self.assertEqual(again["STATUS"][key]["result"], "finished")
                (run,) = Path(again["RUNS"], key).iterdir()
                self.assertEqual(starts(run), NAMES)

    # A routed session passes its mode, names its outputs after it, ignores direct archives and continues its own.
    def test_tool_routing(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen")
            direct, _ = session(tmp, "direct", ["qwen"], Fake({"qwen": "one"}))
            self.assertEqual(outputs(direct), ["hven-run-qwen.tar.gz", "report-qwen.html", "status.txt"])
            shutil.copytree(direct["WORK"], input / "direct-output")

            fake = Fake({"qwen": "one"})
            grouped, printed = session(tmp, "grouped", ["qwen-grouped"], fake)
            self.assertIn("Ignored", printed)
            self.assertEqual(grouped["PREVIOUS"], {})
            command = fake.commands[0]
            self.assertEqual(command[-2:], ["--tool-routing", "grouped"])
            self.assertIn("_qwen-grouped_kaggle", command[command.index("--run") + 1])
            self.assertEqual(outputs(grouped), ["hven-run-qwen-grouped.tar.gz", "report-qwen-grouped.html", "status.txt"])
            status = Path(grouped["WORK"], "status.txt").read_text()
            self.assertIn("EXPERIMENTS = ['qwen-grouped']", status)
            shutil.copytree(grouped["WORK"], input / "grouped-output")

            fake = Fake({"qwen": "solve"})
            again, _ = session(tmp, "again", ["qwen-grouped"], fake)
            self.assertTrue(again["PREVIOUS"]["qwen-grouped"][0].endswith("grouped-output/hven-run-qwen-grouped.tar.gz"))
            self.assertIn("qwen-grouped: finished, 3 of 3", Path(again["WORK"], "status.txt").read_text())

    # The three new models in any order and any datasets, direct then grouped. A run continues only with its own quantization
    # and mode: an archive of the Q3 run renamed as the Q4's is refused, and a grouped session ignores direct archives.
    def test_new_models(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            new = ["ministral-14b-q3", "qwen-9b", "ministral-14b-q4"]
            for i, model in enumerate(new):
                Path(input, f"upload {i}", "files").mkdir(parents=True)
                Path(input, f"upload {i}", "files", FILES[model]).write_text(model)
            fake = Fake({"ministral-14b-q3": "solve", "qwen-9b": "solve", "ministral-14b-q4": "one"})
            direct, _ = session(tmp, "direct", new, fake)
            self.assertEqual([c[c.index("--model") + 1] for c in fake.commands], new)
            self.assertEqual(outputs(direct), sorted([f"hven-run-{m}.tar.gz" for m in new] + [f"report-{m}.html" for m in new] + ["comparison.md", "status.txt"]))
            self.assertIn("ministral-14b-q4: incomplete: 1 of 3 (the time limit", Path(direct["WORK"], "status.txt").read_text())
            Path(input, "mixed").mkdir()
            shutil.copy(Path(direct["WORK"], "hven-run-ministral-14b-q3.tar.gz"), Path(input, "mixed", "hven-run-ministral-14b-q4.tar.gz"))
            mixed, _ = session(tmp, "mixed", ["ministral-14b-q4"], Fake({"ministral-14b-q4": "solve"}))
            self.assertIn("refused", mixed["STATUS"]["ministral-14b-q4"]["result"])
            shutil.rmtree(Path(input, "mixed"))
            shutil.copytree(direct["WORK"], input / "direct-output")

            resumed, _ = session(tmp, "resumed", ["ministral-14b-q4"], Fake({"ministral-14b-q4": "solve"}))
            self.assertIn("ministral-14b-q4: finished, 3 of 3", Path(resumed["WORK"], "status.txt").read_text())
            fake = Fake({m: "solve" for m in new})
            grouped, printed = session(tmp, "grouped", [f"{m}-grouped" for m in new], fake)
            self.assertEqual((grouped["PREVIOUS"], printed.count("Ignored")), ({}, 3))
            self.assertEqual(outputs(grouped), sorted([f"hven-run-{m}-grouped.tar.gz" for m in new] + [f"report-{m}-grouped.html" for m in new] + ["comparison.md", "status.txt"]))

    def test_bad_inputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen", "lfm-think")
            for i, (models, why) in enumerate((([], "at least one"), (["qwen", "qwen"], "twice"), (["gemma"], "Unknown experiments"),
                                               (["lfm-q2-think"], "attach exactly one"))):
                fake = Fake({})
                with self.assertRaises(AssertionError) as refused:
                    session(tmp, f"s{i}", models, fake)
                self.assertIn(why, str(refused.exception))
                self.assertEqual(fake.commands, [])
            weights(Path(tmp, "copy"), "qwen")
            with self.assertRaises(AssertionError) as refused:
                session(tmp, "two-copies", ["qwen"], Fake({}), input=tmp)
            self.assertIn("attach exactly one", str(refused.exception))
            weights(Path(tmp, "wrong"), "lfm-q2-think", content="not the model")
            with self.assertRaises(AssertionError) as refused:
                session(tmp, "checksum", ["lfm-q2-think"], Fake({}), input=Path(tmp, "wrong"))
            self.assertIn("not " + WEIGHTS["lfm-q2-think"][1], str(refused.exception))
            Path(tmp, "run").mkdir()
            Path(tmp, "run", "run.json").write_text("{}")
            for archive, folder, why in (("a", "run", "isn't one run folder"), ("b", "run", "two archives, attach only one")):
                Path(input, archive).mkdir()
                with tarfile.open(Path(input, archive, "hven-run-qwen.tar.gz"), "w:gz") as file:
                    file.add(Path(tmp, folder), arcname="run")
                    file.add(Path(tmp, folder), arcname="another")
                names, _ = session(tmp, f"bad-{archive}", ["qwen"], fake := Fake({}))
                self.assertIn(why, names["STATUS"]["qwen"]["result"])
                self.assertEqual((fake.commands, outputs(names)), ([], ["status.txt"]))

    # Archives that are broken or attached twice stop only the runs that need them.
    def test_bad_attachments(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen", "lfm-think", "qwen-9b")
            solve = {m: "solve" for m in ("qwen", "lfm-think", "qwen-9b")}
            for folder in ("a", "b"):
                (input / folder).mkdir()
                (input / folder / "hven-gate.tar").write_text("not an archive")
            plain, _ = session(tmp, "plain", ["qwen"], Fake(solve))
            self.assertEqual(plain["STATUS"]["qwen"]["result"], "finished")
            twice, _ = session(tmp, "twice", ["qwen", "qwen-wipe"], Fake(solve))
            self.assertEqual(twice["STATUS"]["qwen"]["result"], "finished")
            self.assertIn("two gates", twice["STATUS"]["qwen-wipe"]["result"])

            for folder in ("a", "b"):
                shutil.rmtree(input / folder)
            (input / "runs").mkdir()
            good = Path(plain["WORK"], "hven-run-qwen.tar.gz").read_bytes()
            for name in ("lfm-think", "qwen-9b"):  # a baseline and a run to continue, both cut
                (input / f"runs/hven-run-{name}.tar.gz").write_bytes(good[:len(good) // 2])
            mixed, _ = session(tmp, "mixed", ["qwen", "qwen-9b", "qwen-wipe", "lfm-think-wipe"], fake := Fake(solve))
            results = [s["result"] for s in mixed["STATUS"].values()]
            self.assertEqual((results[0], results[2]), ("finished", "finished"))
            self.assertIn("not started: its archive can't be continued", results[1])
            self.assertIn("not started: needs a finished run of the same setup", results[3])
            self.assertEqual(len(fake.commands), 2)
            self.assertNotIn("hven-run-qwen-9b.tar.gz", outputs(mixed))
            self.assertIn("EXPERIMENTS = ['qwen-9b', 'lfm-think-wipe']", Path(mixed["WORK"], "status.txt").read_text())

    # A crash can cut the answers inside a letter, or leave a line nobody can read: they're exported all the same. Only the plan's scenarios count.
    def test_cut_answers(self):
        for end, result in ((b'{"kind": "turn", "answer": "caff\xc3', "incomplete: 1 of 3 (the benchmark ended"), (b"{broken\n", "incomplete: its answers can't be counted (JSON"),
                            (b'{"kind": "end", "scenario": "of/another-plan", "status": "completed"}\n' * 2, "incomplete: 1 of 3")):
            class Cut(Fake):
                def run(self, command, cwd):
                    done = super().run(command, cwd)
                    with Path(command[command.index("--run") + 1], "answers.jsonl").open("ab") as file:
                        file.write(end)
                    return done
            with tempfile.TemporaryDirectory() as tmp, patch.object(scenario_run, "grade_run"):
                weights(Path(tmp, "input"), "qwen")
                names, _ = session(tmp, "s", ["qwen"], Cut({"qwen": "crash"}))
                self.assertIn(result, names["STATUS"]["qwen"]["result"])
                self.assertIn("hven-run-qwen.tar.gz", outputs(names))
                self.assertIn("EXPERIMENTS = ['qwen']", Path(names["WORK"], "status.txt").read_text())

    def test_two_models_in_order_then_compare(self):
        with tempfile.TemporaryDirectory() as tmp:
            weights(Path(tmp, "input"), "qwen", "lfm-think")
            weights(Path(tmp, "input"), "lfm-q2-think", content="unselected, so never checked")
            fake = Fake({"qwen": "solve", "lfm-think": "solve"})
            names, printed = session(tmp, "s", ["lfm-think", "qwen"], fake)
            self.assertEqual([c[c.index("--model") + 1] for c in fake.commands], ["lfm-think", "qwen"])
            self.assertEqual([c[c.index("--models") + 1] for c in fake.commands],
                             [str(Path(tmp, "input", f"{m}-weights")) for m in ("lfm-think", "qwen")])
            self.assertTrue(all(c[c.index("--deadline") + 1] == str(names["DEADLINE"]) for c in fake.commands))
            self.assertEqual(outputs(names), ["comparison.md", "hven-run-lfm-think.tar.gz", "hven-run-qwen.tar.gz", "report-lfm-think.html",
                                              "report-qwen.html", "status.txt"])
            status = Path(names["WORK"], "status.txt").read_text()
            self.assertIn("lfm-think: finished, 3 of 3 scenarios completed", status)
            self.assertIn("qwen: finished, 3 of 3 scenarios completed", status)
            self.assertIn("Every selected experiment went through all its scenarios", status)

            results = Path(tmp, "results")  # as on this computer: both archives into evaluation/results
            results.mkdir()
            for model in ("lfm-think", "qwen"):
                with tarfile.open(Path(names["WORK"], f"hven-run-{model}.tar.gz")) as archive:
                    archive.extractall(results, filter="data")
            folders = sorted(p.name for p in results.iterdir())
            self.assertEqual(len(folders), 2)
            self.assertTrue(all("_kaggle" in f for f in folders))
            old, argv = scenario_run.RESULTS, sys.argv
            try:
                scenario_run.RESULTS = results
                sys.argv = ["scenario_run.py", "--grade", folders[0]]
                quietly(scenario_run.main)
                sys.argv = ["scenario_run.py", "--compare", *folders]
                with redirect_stdout(StringIO()) as compared:
                    scenario_run.main()
            finally:
                scenario_run.RESULTS, sys.argv = old, argv
            self.assertIn("3 scenarios in common", compared.getvalue())
            for name in FILES["qwen"], FILES["lfm-think"]:
                self.assertIn(name, compared.getvalue())

    # The gate is trained once, before the runs, saved, tried on the messages of the plain runs, and used again by the next session.
    def test_gate(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen")
            TRAINED.clear()
            TRIED.clear()
            fake = Fake({"qwen": "solve"})
            first, _ = session(tmp, "first", ["qwen", "qwen-wipe", "qwen-block"], fake)
            self.assertEqual([c[c.index("--gate-mode") + 1] if "--gate" in c else None for c in fake.commands], [None, "wipe", "block"])
            self.assertEqual((len(TRAINED), TRIED), (1, ["wipe", "block"]))
            self.assertEqual({s["result"] for s in first["STATUS"].values()}, {"finished"})
            self.assertIn("hven-gate.tar", outputs(first))
            self.assertEqual(json.loads(Path(first["GATE"], "preview.json").read_text())["runs"], ["qwen"])
            shutil.copytree(first["WORK"], input / "first-output")
            again, _ = session(tmp, "again", ["qwen-wipe"], Fake({"qwen": "solve"}))
            self.assertEqual((len(TRAINED), again["STATUS"]["qwen-wipe"]["result"]), (1, "finished"))

    # Without a finished plain run to try the gate on, its runs wait. The next session tries it on the attached archive.
    def test_untried_gate(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen")
            TRAINED.clear()
            alone, _ = session(tmp, "alone", ["qwen-wipe"], fake := Fake({"qwen": "solve"}))
            self.assertEqual((fake.commands, alone["STATUS"]["qwen-wipe"]["result"]), ([], "not started: needs a finished run of the same setup without the gate"))
            self.assertIn("EXPERIMENTS = ['qwen-wipe']", Path(alone["WORK"], "status.txt").read_text())
            self.assertFalse(Path(alone["GATE"], "preview.json").exists())
            shutil.copytree(alone["WORK"], input / "gate")

            partial, _ = session(tmp, "partial", ["qwen"], Fake({"qwen": "one"}))
            shutil.copytree(partial["WORK"], input / "plain")
            waiting, _ = session(tmp, "waiting", ["qwen-wipe"], Fake({"qwen": "solve"}))
            self.assertEqual(waiting["STATUS"]["qwen-wipe"]["result"], "not started: needs a finished run of the same setup without the gate")

            shutil.rmtree(input / "plain")
            plain, _ = session(tmp, "plain", ["qwen"], Fake({"qwen": "solve"}))
            shutil.copytree(plain["WORK"], input / "plain")
            tried, _ = session(tmp, "tried", ["qwen-wipe"], Fake({"qwen": "solve"}))
            self.assertEqual((tried["PREVIOUS"], list(tried["PLAIN"]), tried["STATUS"]["qwen-wipe"]["result"]), ({}, ["qwen"], "finished"))
            self.assertEqual(json.loads(Path(tried["GATE"], "preview.json").read_text())["runs"], ["qwen"])
            self.assertEqual(len(TRAINED), 1)

    # A run that lost a scenario ends well but isn't finished: it's exported to continue, not compared, and no gate is tried on it.
    def test_incomplete_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen", "lfm-think")
            names = ["qwen", "lfm-think", "qwen-wipe", "lfm-think-wipe"]
            lost, _ = session(tmp, "lost", names, Fake({"qwen": "solve", "lfm-think": "fail"}))
            self.assertEqual(lost["STATUS"]["lfm-think"]["result"], "incomplete: 2 of 3")
            self.assertEqual(list(lost["finished"]()), ["qwen", "qwen-wipe"])
            # The other model's finished run doesn't count for this one.
            self.assertEqual(lost["STATUS"]["lfm-think-wipe"]["result"], "not started: needs a finished run of the same setup without the gate")
            self.assertIn("EXPERIMENTS = ['lfm-think', 'lfm-think-wipe']", Path(lost["WORK"], "status.txt").read_text())
            self.assertIn("hven-run-lfm-think.tar.gz", outputs(lost))
            shutil.copytree(lost["WORK"], input / "lost-output")
            fake = Fake({"qwen": "solve", "lfm-think": "solve"})
            again, _ = session(tmp, "again", ["lfm-think", "lfm-think-wipe"], fake)
            self.assertEqual({s["result"] for s in again["STATUS"].values()}, {"finished"})

    # Lost scenarios are tried once more in the same folder, only those, and not after the deadline.
    def test_lost_scenarios_again(self):
        with tempfile.TemporaryDirectory() as tmp:
            weights(Path(tmp, "input"), "qwen", "lfm-think")
            fake = Fake({"qwen": "once", "lfm-think": "fail"})
            names, _ = session(tmp, "s", ["qwen", "lfm-think"], fake)
            self.assertEqual([s["result"] for s in names["STATUS"].values()], ["finished", "incomplete: 2 of 3"])
            self.assertEqual([c[c.index("--model") + 1] for c in fake.commands], ["qwen"] * 2 + ["lfm-think"] * 2)
            for i in (0, 2):
                self.assertEqual(fake.commands[i], fake.commands[i + 1])
                self.assertEqual(starts(Path(fake.commands[i][fake.commands[i].index("--run") + 1])), [*NAMES, NAMES[1]])
            late, _ = session(tmp, "late", ["qwen"], fake := Fake({"qwen": "once"}), deadline_in=0.3)
            self.assertEqual((len(fake.commands), late["STATUS"]["qwen"]["result"][:10]), (1, "incomplete"))

    # The try with a model needs all its scenarios. Otherwise only the runs with a gate are lost.
    def test_smoke_test_fails(self):
        for done in (0, 2):
            with tempfile.TemporaryDirectory() as tmp, patch.dict(SMOKE, completed=done):
                weights(Path(tmp, "input"), "qwen")
                failed, _ = session(tmp, "s", ["qwen", "qwen-wipe"], Fake({"qwen": "solve"}))
                self.assertEqual(failed["STATUS"]["qwen"]["result"], "finished")
                self.assertIn(f"gate mode wipe completed {done} of 3 scenarios", failed["STATUS"]["qwen-wipe"]["result"])

    # A later session compares its gates with the attached run without one, and tries the gate again whatever the saved preview says.
    def test_attached_baseline(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen", "lfm-think")
            solve = {"qwen": "solve", "lfm-think": "solve"}
            first, _ = session(tmp, "first", ["qwen", "qwen-wipe"], Fake(solve))
            shutil.copytree(first["WORK"], input / "first-output")
            with patch.dict(GATE_SAYS, worth_running=False):
                poor, _ = session(tmp, "poor", ["qwen-block"], Fake(solve))
            self.assertIn("skipped", poor["STATUS"]["qwen-block"]["result"])
            again, _ = session(tmp, "again", ["qwen-wipe", "qwen-block", "lfm-think-block"], Fake(solve))
            self.assertEqual(list(again["finished"]()), ["qwen", "qwen-wipe", "qwen-block"])
            self.assertIn("needs a finished run of the same setup", again["STATUS"]["lfm-think-block"]["result"])
            table = [line.split(" | ")[0] for line in Path(again["WORK"], "comparison.md").read_text().splitlines() if line.startswith("| 20")]
            self.assertEqual([re.search("_(.*)_", line)[1] for line in table], ["qwen", "qwen-wipe", "qwen-block"] * 2)

            # Not the same experiment: other code, another setup under this name, or other scenarios.
            (run,) = Path(first["RUNS"], "qwen").iterdir()
            made, saved = (json.loads((run / f"{name}.json").read_text()) for name in ("experiment", "run"))
            for change in ({"experiment": {**made, "commit": "b" * 40}}, {"experiment": {**made, "options": made["options"] + ["--temperature", "0"]}},
                           {"run": {**saved, "setup": {**saved["setup"], "gate": {}}}}, {"run": {**saved, "setup": {**saved["setup"], "app_commit": "bbbbbbb"}}},
                           {"run": {**saved, "scenarios": dict(list(saved["scenarios"].items())[:2])}}):
                for name, content in {"experiment": made, "run": saved, **change}.items():
                    (run / f"{name}.json").write_text(json.dumps(content))
                with tarfile.open(input / "first-output/hven-run-qwen.tar.gz", "w:gz") as archive:
                    archive.add(run, arcname=run.name)
                other, printed = session(tmp, "other", ["qwen-block"], fake := Fake(solve))
                self.assertIn("can't be a baseline: AssertionError", printed)
                self.assertEqual((other["ATTACHED"], fake.commands), ({}, []))
                shutil.rmtree(Path(tmp, "other"))

    # A comparison that fails leaves the last good one.
    def test_comparison_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            weights(Path(tmp, "input"), "qwen", "lfm-think", "qwen-9b")
            real = sh

            def failing(command, cwd=None):
                real(command, cwd)
                if "--compare" in command and "qwen-9b" in command:
                    raise subprocess.CalledProcessError(1, command)
            with patch.dict(globals(), {"sh": failing}):
                names, printed = session(tmp, "s", ["qwen", "lfm-think", "qwen-9b"], Fake({m: "solve" for m in ("qwen", "lfm-think", "qwen-9b")}))
            self.assertIn("The comparison failed", printed)
            text = Path(names["WORK"], "comparison.md").read_text()
            self.assertTrue("_lfm-think_" in text and "qwen-9b" not in text)

    # Whatever takes too long is stopped with the processes it started.
    def test_time_limit(self):
        with tempfile.TemporaryDirectory() as tmp:
            names, pid = tools(), Path(tmp, "pid")
            with self.assertRaises(names["OutOfTime"]), redirect_stdout(StringIO()):
                names["limited"](0.01, lambda: names["sh"](f"(sleep 60 & echo $! > {pid}; wait)"))
            state = Path("/proc", pid.read_text().strip(), "stat")
            time.sleep(0.2)
            self.assertTrue(not state.exists() or state.read_text().split()[2] == "Z")
            self.assertEqual(names["limited"](0.01, lambda: "done"), "done")
            time.sleep(0.8)  # and no alarm is left

    # Every step that only the gate needs is under its limit, and costs only the runs with a gate. Without such runs none happens.
    def test_everything_for_the_gate_is_limited(self):
        with tempfile.TemporaryDirectory() as tmp:
            input, commands, real_open = Path(tmp, "input"), [], tarfile.open
            weights(input, "qwen", "lfm-think")
            solve, real_sh = {"qwen": "solve", "lfm-think": "solve"}, tools()["sh"]
            first, _ = session(tmp, "first", ["qwen", "qwen-wipe"], Fake(solve))
            shutil.copytree(first["WORK"], input / "first")
            wanted = ["lfm-think", "qwen-block"]  # qwen itself is attached
            for step in ("import torch", "--grade", "hven-gate.tar", "--gate-mode", "--preview", "train.py"):
                if step == "train.py":
                    (input / "first/hven-gate.tar").unlink()

                def stalling(command, cwd=None):
                    commands.append(command)
                    real_sh("sleep 60") if step in command and "/lfm-think/" not in command else sh(command, cwd)

                def opening(path, *args):
                    if step in str(path) and not args:
                        time.sleep(60)
                    return real_open(path, *args)
                began = time.time()
                with patch.object(tarfile, "open", opening):
                    names, _ = session(tmp, step.strip("-").replace(" ", "-")[:5], wanted, Fake(solve), sh=stalling, GATE_MINUTES=0.05, PREVIEW_MINUTES=0.02)
                self.assertEqual(names["STATUS"]["lfm-think"]["result"], "finished", step)
                self.assertIn("not started: the gate failed: OutOfTime", names["STATUS"]["qwen-block"]["result"], step)
                self.assertLess(time.time() - began, 30)
            commands.clear()
            session(tmp, "none", ["lfm-think"], Fake(solve), sh=lambda command, cwd=None: (commands.append(command), sh(command, cwd)))
            self.assertEqual([c for c in commands if "/lfm-think/" not in c and not c.startswith("ls ")], [])

    # A saved gate whose weights aren't those it was tested with doesn't run, and isn't saved again.
    def test_changed_gate(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen")
            first, _ = session(tmp, "first", ["qwen", "qwen-wipe"], Fake({"qwen": "solve"}))
            Path(first["GATE"], "model.safetensors").write_text("others")
            (input / "gate").mkdir()
            with tarfile.open(input / "gate/hven-gate.tar", "w") as archive:
                archive.add(first["GATE"], arcname="hven-gate")
            changed, _ = session(tmp, "changed", ["qwen", "qwen-wipe"], Fake({"qwen": "solve"}))
            self.assertEqual(changed["STATUS"]["qwen"]["result"], "finished")
            self.assertIn("not started: the gate failed: AssertionError", changed["STATUS"]["qwen-wipe"]["result"])
            self.assertNotIn("hven-gate.tar", outputs(changed))

    # A gate that can't be trained, or isn't good enough, only costs its own runs.
    def test_gate_problems(self):
        with tempfile.TemporaryDirectory() as tmp:
            weights(Path(tmp, "input"), "qwen")
            names = ["qwen", "qwen-wipe", "qwen-block", "qwen-grouped"]
            with patch.dict(GATE_SAYS, worth_running=False):
                poor, _ = session(tmp, "poor", names, Fake({"qwen": "solve"}))
            status = Path(poor["WORK"], "status.txt").read_text()
            self.assertIn("qwen-wipe: skipped: the gate silences 8 of 10 chat messages and blocks 1 of 90 requests", status)
            self.assertIn("qwen-grouped: finished", status)
            self.assertIn("went through all its scenarios, except the skipped ones", status)

            real = sh

            def failing(command, cwd=None):
                if "train.py" in command:
                    raise subprocess.CalledProcessError(1, command)
                real(command, cwd)
            with patch.dict(globals(), {"sh": failing}):
                failed, _ = session(tmp, "failed", names, Fake({"qwen": "solve"}))
            status = Path(failed["WORK"], "status.txt").read_text()
            self.assertIn("qwen-block: not started: the gate failed: CalledProcessError", status)
            self.assertIn("qwen-grouped: finished", status)
            self.assertIn("EXPERIMENTS = ['qwen-wipe', 'qwen-block']", status)

    # What the gate reads and what reaches the runner: Hven's last reply, forgotten in a new chat. A tie may act.
    def test_gate_decides(self):
        asked, sent = [], []

        class Gated(scenario_run.Laptop):
            def __init__(self):
                self.gate, self.said, self.timeout = self, "", 1
                self.threshold, self.runner = 0.5, type("Runner", (), {"stdin": self})()

            def probability(self, said, message, shared):
                asked.append((said, message, shared))
                return {"thanks": 0.1, "maybe": 0.5}.get(message, 0.9)

            def write(self, line):
                sent.append(json.loads(line))

            def flush(self):
                pass
        host = Gated()
        turns = [{"id": f"x#{i}", "message": m, "new_chat": new, **more} for i, (m, new, more) in enumerate(
            [("add milk", True, {}), ("thanks", False, {"shared": "a page"}), ("maybe", True, {})], 1)]
        answers = [{"id": "x#1", "final_answer": "Added milk."}, {"id": "x#2", "final_answer": "Sure."}, {"id": "x#3", "final_answer": "Hm."}]
        with patch.object(scenario_run, "read", side_effect=[{**a, "results": [], "stop_reason": "answered"} for a in answers]):
            records = [host.ask(turn) for turn in turns]
        self.assertEqual(asked, [("", "add milk", ""), ("Added milk.", "thanks", "a page"), ("", "maybe", "")])
        self.assertEqual([r["may_act"] for r in records], [True, False, True])
        self.assertEqual([s["may_act"] for s in sent], [True, False, True])
        self.assertEqual(records[1]["act_probability"], 0.1)
        self.assertTrue(all(r["gate_s"] >= 0 for r in records))

    def test_single_model(self):
        with tempfile.TemporaryDirectory() as tmp:
            weights(Path(tmp, "input"), "lfm-q2-think")
            names, _ = session(tmp, "s", ["lfm-q2-think"], Fake({"lfm-q2-think": "solve"}))
            self.assertEqual(outputs(names), ["hven-run-lfm-q2-think.tar.gz", "report-lfm-q2-think.html", "status.txt"])

    def test_shared_deadline(self):
        with tempfile.TemporaryDirectory() as tmp:
            weights(Path(tmp, "input"), "qwen", "lfm-think")
            fake = Fake({"qwen": "one", "lfm-think": "solve"})
            names, _ = session(tmp, "s", ["qwen", "lfm-think"], fake, deadline_in=0.5)
            self.assertEqual(len(fake.commands), 1)
            self.assertEqual(outputs(names), ["hven-run-qwen.tar.gz", "report-qwen.html", "status.txt"])
            status = Path(names["WORK"], "status.txt").read_text()
            self.assertIn("qwen: incomplete: 1 of 3 (the time limit", status)
            self.assertIn("1 of 3 scenarios completed", status)
            self.assertIn("lfm-think: not started: the time limit had passed", status)
            self.assertIn("EXPERIMENTS = ['qwen', 'lfm-think']", status)

    def test_second_model_fails(self):
        for how, result, archive in (("crash", "incomplete: 1 of 3 (the benchmark ended with an error", True),
                                     ("refuse", "refused or couldn't start", False),
                                     ("raise", "failed in the notebook: OSError: the disk is full", False)):
            with tempfile.TemporaryDirectory() as tmp:
                weights(Path(tmp, "input"), "qwen", "lfm-think")
                names, _ = session(tmp, "s", ["qwen", "lfm-think"], Fake({"qwen": "solve", "lfm-think": how}))
                self.assertIn("hven-run-qwen.tar.gz", outputs(names))
                self.assertEqual("hven-run-lfm-think.tar.gz" in outputs(names), archive, how)
                status = Path(names["WORK"], "status.txt").read_text()
                self.assertIn("qwen: finished, 3 of 3", status)
                self.assertIn(f"lfm-think: {result}", status)
                self.assertIn("EXPERIMENTS = ['lfm-think']", status)
                with tarfile.open(Path(names["WORK"], "hven-run-qwen.tar.gz")) as file:
                    self.assertTrue(any(n.endswith("/grades.jsonl") for n in file.getnames()))

    def test_resume_only_the_unfinished_model(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen", "lfm-think")
            first, _ = session(tmp, "first", ["qwen", "lfm-think"], Fake({"qwen": "solve", "lfm-think": "one"}))
            self.assertIn("lfm-think: incomplete: 1 of 3", Path(first["WORK"], "status.txt").read_text())
            shutil.copytree(first["WORK"], input / "first-output")  # the previous version's output, as an input

            refused, _ = session(tmp, "refused", ["lfm-think"], Fake({"lfm-think": "solve"}, setup={"build_sha256": "rebuilt"}))
            self.assertIn("refused", refused["STATUS"]["lfm-think"]["result"])
            self.assertEqual(outputs(refused), ["status.txt"])

            fake = Fake({"lfm-think": "solve"})
            second, printed = session(tmp, "second", ["lfm-think"], fake)
            self.assertIn("Ignored", printed)
            self.assertNotIn("qwen", second["PREVIOUS"])
            run = Path(fake.commands[0][fake.commands[0].index("--run") + 1])
            self.assertEqual(run.parent, Path(second["RUNS"], "lfm-think"))
            self.assertEqual(starts(run), [NAMES[0], NAMES[1], NAMES[2]])
            self.assertEqual(outputs(second), ["hven-run-lfm-think.tar.gz", "report-lfm-think.html", "status.txt"])
            self.assertIn("lfm-think: finished, 3 of 3", Path(second["WORK"], "status.txt").read_text())
            with tarfile.open(Path(second["WORK"], "hven-run-lfm-think.tar.gz")) as file:
                self.assertEqual({n.split("/")[0] for n in file.getnames()}, {run.name})

            fake = Fake({"qwen": "solve"})
            again, _ = session(tmp, "again", ["qwen"], fake)  # a finished model reruns nothing
            run = Path(fake.commands[0][fake.commands[0].index("--run") + 1])
            self.assertEqual(starts(run), NAMES)
            self.assertIn("qwen: finished, 3 of 3", Path(again["WORK"], "status.txt").read_text())


if __name__ == "__main__":
    unittest.main()
