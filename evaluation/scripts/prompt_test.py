#!/usr/bin/env python3
# Compares the prompts of PromptVariant.kt on this computer: the same cases and seed for every model and prompt, through
# laptop_test.py. Then a report, each model first and all of them together last. Everything stays in bench/prompts/.
# Run: python3 evaluation/scripts/prompt_test.py [--models qwen,gemma]. Finished runs are kept; --report only reads them.
import argparse
import json
import re
import subprocess
import sys
from collections import Counter
from pathlib import Path
from statistics import median

from bench_cases import errors
from phone import CALL

ROOT = Path(__file__).resolve().parents[2]
CASES, OUT = ROOT / "bench/prompts.jsonl", ROOT / "bench/prompts"
PROMPTS = "ABC"
ACTIONS = {t["name"] for t in json.loads((ROOT / "core/src/commonMain/resources/tools.json").read_text()) if t["hven"]["kind"] == "action"}
CHAT = ("greeting", "conversation", "knowledge", "trap")  # groups whose replies have no reason to name a date

MONTH = "(?:january|february|march|april|may|june|july|august|september|october|november|december)"
DATE = re.compile(rf"\b20[23]\d(?:-\d\d-\d\d)?\b|\b\d{{1,2}}:\d\d\b|\b\d{{1,2}} ?[ap]\.?m\b|\b{MONTH} \d{{1,2}}(?:st|nd|rd|th)?\b"
                  rf"|\b\d{{1,2}}(?:st|nd|rd|th)? (?:of )?{MONTH}\b|\b(?:mon|tues|wednes|thurs|fri|satur|sun)day", re.I)


# A model output as its reasoning and the rest. Reasoning that was cut has no end marker.
def split(output):
    if "<think>" not in output:
        return "", output
    reasoning, _, rest = output.rpartition("</think>")
    return (reasoning, rest) if reasoning else (output, "")


# The dates and times in a text that aren't in the known one, usually the user's message.
def dates(text, known):
    numbers, known = {int(n) for n in re.findall(r"\d+", known)}, known.lower()
    return [d for d in DATE.findall(text) if not all(int(w) in numbers if w.isdigit() else w in known
                                                     for w in re.findall(r"\d+|[a-z]{3,}", d.lower()))]


# What one answer did: whether it's right, the tools nobody needed (also those that failed or were cut), and stray dates.
def judge(case, answer, setup):
    calls = [(c["name"], c["outcome"] in ("success", "opened_app")) for c in answer["tool_calls"]]
    outputs = [split(o) for o in answer["outputs"]]
    for _, text in outputs[len(calls):]:
        calls += [(a or b or c, False) for a, b, c in re.findall(CALL, text)]
    needed = case.get("calls", [])
    extra = [name for name, _ in calls if name not in needed + case.get("allowed", [])]
    for name in set(needed) & ACTIONS:
        extra += [name] * (calls.count((name, True)) - case.get("most", 1))
    actions = [name for name in extra if name in ACTIONS]
    fails = errors({**case, "legacy": True}, answer, setup) + [f"unsolicited {name}" for name in actions]
    reply = " ".join(re.split(CALL, text)[0] for _, text in outputs)
    if "only_dates" in case and (wrong := dates(reply, case["only_dates"])):
        fails.append(f"wrong date {wrong}")
    stray = case["name"].split("/")[0] in CHAT and not case.get("dates_ok")
    return {"case": case["name"], "fails": fails, "right": not fails, "actions": actions, "reads": [n for n in extra if n not in ACTIONS],
            "reply_dates": dates(reply, case["message"]) if stray else [],
            "thought_dates": dates(" ".join(thought for thought, _ in outputs), case["message"]) if stray else [],
            "tokens": answer["answer_tokens"], "reasoning": answer["reasoning_tokens"], "seconds": answer["seconds"], "stop": answer["stop_reason"]}


# The answers of one finished run, judged now, or None. Runs of older cases don't count.
def load(path, cases):
    if not path.is_file() or not path.stat().st_size:
        return None
    setup, *answers = map(json.loads, path.read_text().splitlines())
    if [(a["case"], a["message"]) for a in answers] != [(c["name"], c["message"]) for c in cases]:
        return None
    return setup, [judge(c, a, setup) for c, a in zip(cases, answers)]


def table(head, rows):
    return ["| " + " | ".join(map(str, row)) + " |" for row in [head, ["---"] * len(head), *rows]] + [""]


# One table row per prompt, one per group of cases, and which cases each prompt fixes or breaks.
# answers: prompt → judged answers, in the same order for every prompt. pooled: models are mixed, so no seconds or names.
def compare(answers, pooled=False):
    rows = []
    for prompt, done in answers.items():
        stops = ", ".join(f"{stop} {n}" for stop, n in Counter(a["stop"] for a in done).most_common())
        rows.append([prompt, f"{sum(a['right'] for a in done)} of {len(done)}", sum(len(a["actions"]) for a in done), sum(len(a["reads"]) for a in done),
                     sum(bool(a["reply_dates"]) for a in done), sum(bool(a["thought_dates"]) for a in done), sum(a["tokens"] for a in done),
                     sum(a["reasoning"] for a in done), "–" if pooled else f"{median(a['seconds'] for a in done):.1f}", stops])
    lines = table(["Prompt", "Correct", "Unsolicited actions", "Unnecessary reads", "Replies with stray dates", "Reasoning with stray dates",
                   "Tokens written", "of them reasoning", "Median seconds", "Ended with"], rows)
    groups = list(dict.fromkeys(a["case"].split("/")[0] for a in next(iter(answers.values()))))
    lines += table(["Correct by group", *groups], [[prompt, *(sum(a["right"] for a in done if a["case"].startswith(g + "/")) for g in groups)]
                                                  for prompt, done in answers.items()])
    for old, new in ("AB", "AC", "BC"):
        if old in answers and new in answers:
            pairs = list(zip(answers[old], answers[new]))
            fixed = [b["case"] for a, b in pairs if b["right"] and not a["right"]]
            broken = [b["case"] for a, b in pairs if a["right"] and not b["right"]]
            fixed, broken = (f"{len(names)}" + (f" ({', '.join(names)})" if names and not pooled else "") for names in (fixed, broken))
            lines.append(f"- {old} → {new}: fixes {fixed}, breaks {broken}")
    return lines + [""]


def report(models, cases, seed):
    runs = {(m, p): run for m in models for p in PROMPTS if (run := load(OUT / f"{m}-{p}-{seed}.jsonl", cases))}
    lines = [f"# Prompt comparison, seed {seed}", ""]
    for model in models:
        done = {p: runs[model, p] for p in PROMPTS if (model, p) in runs}
        if not done:
            continue
        lines += [f"## {model}", "", "Prompt hashes: " + ", ".join(f"{p} `{setup['prompt_sha256'][:8]}`" for p, (setup, _) in done.items()), ""]
        lines += compare({p: answers for p, (_, answers) in done.items()})
        for p, (_, answers) in done.items():
            lines += [f"- {p} {a['case']}: {'; '.join(a['fails'])}" for a in answers if a["fails"]]
            lines += [f"- {p} {a['case']}: stray dates {a['reply_dates']}" for a in answers if a["reply_dates"]]
        lines.append("")
    whole = [m for m in models if all((m, p) in runs for p in PROMPTS)]
    if len(whole) > 1:
        lines += [f"## Together: {', '.join(whole)}", ""] + compare({p: [a for m in whole for a in runs[m, p][1]] for p in PROMPTS}, pooled=True)
    missing = [f"{m} {p}" for m in models for p in PROMPTS if (m, p) not in runs]
    return "\n".join(lines + ([f"Not finished: {', '.join(missing)}"] if missing else []))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--models", default="qwen,gemma,lfm-q2-think", help="names of ModelConfig.kt, comma-separated")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--report", action="store_true", help="only write the report")
    args = parser.parse_args()
    models = args.models.split(",")
    cases = [json.loads(line) for line in CASES.read_text().splitlines() if line.strip() and not line.startswith("#")]
    for model in models if not args.report else []:
        for prompt in PROMPTS:
            out = OUT / f"{model}-{prompt}-{args.seed}.jsonl"
            if load(out, cases):
                continue
            print(f"\n{model}, prompt {prompt}", flush=True)
            subprocess.run([sys.executable, ROOT / "evaluation/scripts/laptop_test.py", "--model", model, "--prompt", prompt, "--seed", str(args.seed),
                            "--cases", CASES, "--out", out])
    OUT.mkdir(exist_ok=True)
    text = report(models, cases, args.seed)
    (OUT / f"report-{args.seed}.md").write_text(text)
    print(text)


if __name__ == "__main__":
    main()
