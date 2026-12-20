#!/usr/bin/env python3
# A whole run without a model, for evaluation/bench.ipynb's stop and continue: each scenario answered by its own solution
# (SolutionsKt), a deadline, an export, a restore elsewhere, a continuation and runs that don't match. Then the notebook's
# export cells: a refusal exports nothing, an error after the run began still exports.
# Run: ./gradlew :evaluation:installDist, then python3 -B evaluation/scripts/test_run.py
import json
import os
import shutil
import subprocess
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



# The notebook's run and export cells, with the benchmark and shell commands replaced: wrote says whether the benchmark
# added to answers.jsonl, code is its exit code. Returns the archive, or the exception.
def notebook(folder, work, wrote, code):
    cells = [''.join(c["source"]) for c in json.loads(NOTEBOOK.read_text())["cells"]]
    run_cell, export_cell = (next(c for c in cells if c.startswith(head)) for head in ("# Run:", "# Export:"))

    class Benchmark:
        @staticmethod
        def run(command, cwd):
            if wrote:
                with open(folder / "answers.jsonl", "a") as file:
                    file.write("{}\n")
            return subprocess.CompletedProcess(command, code)

    def sh(command, cwd=None):
        if "report_html.py" in command:
            (folder / "report.html").write_text("<!DOCTYPE html>")

    names = {"os": os, "time": time, "shutil": shutil, "subprocess": Benchmark, "sh": sh, "RUN": str(folder), "WORK": str(work),
             "MODELS": "m", "MODEL": "lfm-q2-think", "PROMPT": "A", "SEED": 42, "CHECKOUT": ".", "SESSION_START": 0, "SETUP_DONE": 0,
             "STOP_AFTER_HOURS": 10}
    try:
        quietly(exec, run_cell, names)
        quietly(exec, "import tarfile\n" + export_cell, names)
    except RuntimeError as e:
        return e
    return work / "hven-run.tar.gz"


class NotebookExport(unittest.TestCase):
    def test_refusal_error_and_success(self):
        for wrote, code, exported, stopped in ((False, 1, False, None), (True, 1, True, "ended with an error"), (False, 0, True, None)):
            with tempfile.TemporaryDirectory() as tmp:
                folder, work = Path(tmp, "run"), Path(tmp, "work")
                folder.mkdir()
                work.mkdir()
                (folder / "run.json").write_text("{}")
                (folder / "answers.jsonl").write_text("{}\n")
                result = notebook(folder, work, wrote, code)
                self.assertEqual(isinstance(result, Path) and result.is_file(), exported, (wrote, code, result))
                self.assertEqual((folder / "stopped.txt").exists(), stopped is not None)
                if stopped:
                    self.assertIn(stopped, (folder / "stopped.txt").read_text())


if __name__ == "__main__":
    unittest.main()
