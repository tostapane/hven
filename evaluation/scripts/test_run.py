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
    return {head: next(c for c in sources if c.startswith(head)) for head in ("# Configure", "# Inputs", "# One model", "# Run:", "# Status")}


# Puts each model's made-up weights in its own dataset folder under input, as Kaggle mounts them.
def weights(input, *models, content=None):
    for model in models:
        folder = Path(input, f"{model}-weights")
        folder.mkdir(parents=True, exist_ok=True)
        (folder / FILES[model]).write_text(content or model)


# Stands in for the benchmark process. How each model behaves: "solve" runs it for real with Solved, "one" also but stops
# after the first scenario, "crash" stops there with an error, "refuse" writes nothing, "raise" breaks the notebook.
class Fake:
    CalledProcessError = subprocess.CalledProcessError

    def __init__(self, behaviour, setup=None):
        self.behaviour, self.setup, self.commands = behaviour, setup or {}, []

    def run(self, command, cwd):
        self.commands.append(command)
        value = lambda flag: command[command.index(flag) + 1]
        model, folder, deadline = value("--model"), Path(value("--run")), float(value("--deadline"))
        how = self.behaviour[model]
        mode = value("--tool-routing") if "--tool-routing" in command else "direct"
        setup = {**SETUP, "model": FILES[model], "tool_routing": mode, **self.setup}
        try:
            if how == "raise":
                raise OSError("the disk is full")
            if how == "refuse":
                return subprocess.CompletedProcess(command, 1)
            seconds, deadline = (1.0, time.time() + 0.5) if how in ("one", "crash") else (0.0, deadline)
            run(Solved(SCENARIOS, setup=setup, seconds=seconds), SCENARIOS, folder, deadline)
            if how == "crash":
                (folder / "stopped.txt").unlink()
            return subprocess.CompletedProcess(command, 1 if how == "crash" else 0)
        except SystemExit as refused:
            print(refused)
            return subprocess.CompletedProcess(command, 1)


def sh(command, cwd=None):
    if "--grade" in command:
        quietly(scenario_run.grade_run, Path(command.split("--grade ")[1]))
    elif "report_html.py" in command:
        report = Path(command.split()[-1])
        (report.parent / "report.html").write_text(page(report.read_text(), "run"))


# One session in tmp/name: returns the namespace (STATUS, FILES, PREVIOUS…), the fake and what it printed.
def session(tmp, name, models, fake, input=None, deadline_in=3600, routing="direct", experiments=None):
    work, runs = Path(tmp, name, "working"), Path(tmp, name, "runs")
    work.mkdir(parents=True)
    names = {"os": os, "time": time, "shutil": shutil, "subprocess": fake, "sh": sh, "WEIGHTS": WEIGHTS,
             "INPUT": str(input or Path(tmp, "input")), "WORK": str(work), "RUNS": str(runs), "CHECKOUT": ".", "PROMPT": "A", "SEED": 42,
             "HVEN_COMMIT": "a" * 40, "SESSION_START": time.time(), "SETUP_DONE": time.time(), "DEADLINE": time.time() + deadline_in,
             "EXPERIMENTS": experiments if experiments is not None else [(m, routing) for m in models]}
    out = StringIO()
    with redirect_stdout(out):
        for head in ("# Inputs", "# One model", "# Run:", "# Status"):
            exec(cells()[head], names)
    return names, out.getvalue()


def outputs(names):
    return sorted(os.listdir(names["WORK"]))


class Notebook(unittest.TestCase):
    # The commit is left for the owner to set after pushing: without a full SHA the first cell stops.
    def test_configuration(self):
        config = cells()["# Configure"]
        with self.assertRaisesRegex(AssertionError, "full 40-character SHA"):
            exec(config, {})
        names = {}
        exec(re.sub(r'(?m)^HVEN_COMMIT = ""', 'HVEN_COMMIT = "' + "b" * 40 + '"', config), names)
        self.assertEqual(names["EXPERIMENTS"], [(m, mode) for m in ("qwen-9b", "ministral-14b-q4") for mode in ("direct", "grouped")])
        self.assertEqual({m: names["WEIGHTS"][m][0] for m in FILES}, FILES)
        self.assertTrue(all(len(sha) == 64 for _, sha in names["WEIGHTS"].values()))
        self.assertEqual(names["DEADLINE"] - names["SESSION_START"], 10 * 3600)

    def test_both_tool_lists_in_one_session(self):
        with tempfile.TemporaryDirectory() as tmp:
            inputs = Path(tmp, "input")
            models = ["qwen-9b", "ministral-14b-q4"]
            weights(inputs, *models)
            pairs = [(m, mode) for m in models for mode in ("direct", "grouped")]
            fake = Fake({m: "solve" for m in models})
            first, _ = session(tmp, "first", models, fake, experiments=pairs)
            self.assertEqual([(c[c.index("--model") + 1], c[c.index("--tool-routing") + 1] if "--tool-routing" in c else "direct")
                              for c in fake.commands], pairs)
            tags = [m + suffix for m in models for suffix in ("", "-grouped")]
            self.assertEqual(list(first["STATUS"]), tags)
            self.assertEqual(outputs(first), sorted(["status.txt"] + [f"hven-run-{k}.tar.gz" for k in tags]
                                                     + [f"report-{k}.html" for k in tags]))
            self.assertEqual(len({c[c.index("--run") + 1] for c in fake.commands}), 4)
            self.assertTrue(all(c[c.index("--deadline") + 1] == str(first["DEADLINE"]) for c in fake.commands))
            shutil.copytree(first["WORK"], inputs / "previous")
            again, _ = session(tmp, "next", models, Fake({m: "solve" for m in models}), experiments=pairs)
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

            fake = Fake({"qwen": "one"}, setup={"tool_routing": "grouped"})
            grouped, printed = session(tmp, "grouped", ["qwen"], fake, routing="grouped")
            self.assertIn("Ignored", printed)
            self.assertEqual(grouped["PREVIOUS"], {})
            command = fake.commands[0]
            self.assertEqual(command[-2:], ["--tool-routing", "grouped"])
            self.assertIn("_routing-grouped_kaggle", command[command.index("--run") + 1])
            self.assertEqual(outputs(grouped), ["hven-run-qwen-grouped.tar.gz", "report-qwen-grouped.html", "status.txt"])
            status = Path(grouped["WORK"], "status.txt").read_text()
            self.assertIn("EXPERIMENTS = [('qwen', 'grouped')]", status)
            shutil.copytree(grouped["WORK"], input / "grouped-output")

            fake = Fake({"qwen": "solve"}, setup={"tool_routing": "grouped"})
            again, _ = session(tmp, "again", ["qwen"], fake, routing="grouped")
            self.assertTrue(again["PREVIOUS"]["qwen-grouped"].endswith("grouped-output/hven-run-qwen-grouped.tar.gz"))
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
            self.assertEqual(outputs(direct), sorted([f"hven-run-{m}.tar.gz" for m in new] + [f"report-{m}.html" for m in new] + ["status.txt"]))
            self.assertIn("ministral-14b-q4: partial run", Path(direct["WORK"], "status.txt").read_text())
            Path(input, "mixed").mkdir()
            shutil.copy(Path(direct["WORK"], "hven-run-ministral-14b-q3.tar.gz"), Path(input, "mixed", "hven-run-ministral-14b-q4.tar.gz"))
            mixed, _ = session(tmp, "mixed", ["ministral-14b-q4"], Fake({"ministral-14b-q4": "solve"}))
            self.assertIn("refused", mixed["STATUS"]["ministral-14b-q4"]["result"])
            shutil.rmtree(Path(input, "mixed"))
            shutil.copytree(direct["WORK"], input / "direct-output")

            resumed, _ = session(tmp, "resumed", ["ministral-14b-q4"], Fake({"ministral-14b-q4": "solve"}))
            self.assertIn("ministral-14b-q4: finished, 3 of 3", Path(resumed["WORK"], "status.txt").read_text())
            fake = Fake({m: "solve" for m in new}, setup={"tool_routing": "grouped"})
            grouped, printed = session(tmp, "grouped", new, fake, routing="grouped")
            self.assertEqual((grouped["PREVIOUS"], printed.count("Ignored")), ({}, 3))
            self.assertEqual(outputs(grouped), sorted([f"hven-run-{m}-grouped.tar.gz" for m in new] + [f"report-{m}-grouped.html" for m in new] + ["status.txt"]))

    def test_bad_inputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen", "lfm-think")
            for i, (models, why) in enumerate((([], "at least one"), (["qwen", "qwen"], "twice"), (["gemma"], "Unknown models"),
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
            for archive, folder in (("a", "run"), ("b", "run")):
                Path(input, archive).mkdir()
                with tarfile.open(Path(input, archive, "hven-run-qwen.tar.gz"), "w:gz") as file:
                    file.add(Path(tmp, folder), arcname="run")
            with self.assertRaises(AssertionError) as refused:
                session(tmp, "two-archives", ["qwen"], Fake({}))
            self.assertIn("Two archives for qwen", str(refused.exception))
            shutil.rmtree(Path(input, "b"))
            with tarfile.open(Path(input, "a", "hven-run-qwen.tar.gz"), "w:gz") as file:
                file.add(Path(input, "qwen-weights"), arcname="run")
            with self.assertRaises(AssertionError) as refused:
                session(tmp, "not-a-run", ["qwen"], Fake({}))
            self.assertIn("isn't one run folder", str(refused.exception))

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
            self.assertEqual(outputs(names), ["hven-run-lfm-think.tar.gz", "hven-run-qwen.tar.gz", "report-lfm-think.html",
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
            graded = sum(g["strict"] is not None for g in scenario_run.lines(results / folders[1] / "grades.jsonl"))  # not waiting for a person
            self.assertIn(f"{graded} scenarios in common", compared.getvalue())
            for name in FILES["qwen"], FILES["lfm-think"]:
                self.assertIn(name, compared.getvalue())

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
            self.assertIn("qwen: partial run: the time limit", status)
            self.assertIn("1 of 3 scenarios completed", status)
            self.assertIn("lfm-think: not started: the time limit had passed", status)
            self.assertIn("EXPERIMENTS = [('qwen', 'direct'), ('lfm-think', 'direct')]", status)

    def test_second_model_fails(self):
        for how, result, archive in (("crash", "partial run: the benchmark ended with an error", True),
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
                self.assertIn("EXPERIMENTS = [('lfm-think', 'direct')]", status)
                with tarfile.open(Path(names["WORK"], "hven-run-qwen.tar.gz")) as file:
                    self.assertTrue(any(n.endswith("/grades.jsonl") for n in file.getnames()))

    def test_resume_only_the_unfinished_model(self):
        with tempfile.TemporaryDirectory() as tmp:
            input = Path(tmp, "input")
            weights(input, "qwen", "lfm-think")
            first, _ = session(tmp, "first", ["qwen", "lfm-think"], Fake({"qwen": "solve", "lfm-think": "one"}))
            self.assertIn("lfm-think: partial run", Path(first["WORK"], "status.txt").read_text())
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
