#!/usr/bin/env python3
# Compares the prompts of PromptVariant.kt on this computer: the same cases and seed for every model and prompt, through
# laptop_test.py. Then a report, each model first and all of them together last. Everything stays in bench/prompts/ or --out.
# Run: python3 evaluation/scripts/prompt_test.py [--models qwen,gemma] [--prompts A,G] [--cases FILE]. laptop_test.py keeps finished answers
# only if they were made the same way (prompt hash, model file, seed…), and stops otherwise. --report only reads them.
import argparse
import json
import re
import subprocess
import sys
from collections import Counter
from itertools import combinations
from pathlib import Path
from statistics import median

from bench_cases import errors
from phone import CALL

ROOT = Path(__file__).resolve().parents[2]
CASES, OUT = ROOT / "bench/prompts.jsonl", ROOT / "bench/prompts"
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


# Gemma's reasoning with the markers of the other models, so it isn't taken for its reply.
def marked(output):
    return output.replace("<|channel>thought", "<think>").replace("<channel|>", "</think>")


# Whether a call read the clock here: it must have worked and returned the time Hven saw. With at, time_in only converts a given time.
def reads_clock(call, clock):
    asked = call["name"] == "current_datetime" or (call["name"] == "time_in" and call["args"].get("place", "").strip().lower() == "here" and not call["args"].get("at"))
    return asked and call["outcome"] == "success" and clock.replace("T", " ") in call["result"]


# Calls written as ordinary text, such as add_note(text="milk") or {"name": "add_note"}. Hven can't run them, so nothing happened.
# Names that are also words, such as "volume (up or down)", need an argument after a space.
NAMES = "|".join(t["name"] for t in json.loads((ROOT / "core/src/commonMain/resources/tools.json").read_text()))
AS_TEXT = re.compile(rf'\b(?=\w+_\w+)({NAMES})\s*\(|\b({NAMES})(?:\(|\s+\((?=\s*(?:\w+\s*=|["\')])))|"(?:tool_name|name|tool|function)"\s*:\s*"({NAMES})"')
MARKERS = ("<tool_call>", "<|tool_call>", "<|tool_call_start|>", "[TOOL_CALLS]")


# How the last output tried to call a tool without success: "cut" by a limit, "malformed" though finished, or None.
def broken_call(answer):
    if len(answer["outputs"]) <= len(answer["tool_calls"]) or not any(m in split(answer["outputs"][-1])[1] for m in MARKERS):
        return None
    return "malformed" if answer["stop_reason"] == "answered" else "cut"


# For cases with clock_first: a clock was read before the first action was tried. An action after a delay doesn't need one, because
# Hven counts the delay itself.
def clock_errors(case, calls, clock):
    first = next((i for i, c in enumerate(calls) if c["name"] in ACTIONS), len(calls))
    args = calls[first]["args"] if first < len(calls) else {}
    fine = any(reads_clock(c, clock) for c in calls[:first]) or "in" in args or args.get("when", "").startswith("in ")
    return [] if fine or not case.get("clock_first") else ["no clock read first"]


# What one answer did: whether it's right, the tools nobody needed (also those that failed or were cut), and stray dates.
def judge(case, answer, setup):
    answer = {**answer, "outputs": [marked(o) for o in answer["outputs"]]}
    calls = [(c["name"], "executed" if c["outcome"] in ("success", "opened_app") else "rejected") for c in answer["tool_calls"]]
    outputs = [split(o) for o in answer["outputs"]]
    broken = broken_call(answer)
    if broken:
        calls += [("".join(name), broken) for name in re.findall(CALL, outputs[-1][1])]
    needed = case.get("calls", [])
    unasked = [(name, end) for name, end in calls if name not in needed + case.get("allowed", [])]
    extra = [name for name, _ in unasked]
    for name in set(needed) & ACTIONS:
        again = calls.count((name, "executed")) - case.get("most", 1)
        extra += [name] * again
        unasked += [(name, "executed")] * again
    actions = [name for name in extra if name in ACTIONS]
    fails = errors({**case, "legacy": True}, answer, setup) + [f"unsolicited {name}" for name in actions]
    fails += clock_errors(case, answer["tool_calls"], setup["clock"])
    reply = " ".join(re.split(CALL, text)[0] for _, text in outputs)
    plain = " ".join(text.split(next((m for m in MARKERS if m in text), "\0"))[0] for _, text in outputs)
    as_text = sorted({a or b or c for a, b, c in AS_TEXT.findall(plain)})
    chat = case["name"].split("/")[0] in CHAT
    if chat and as_text:
        fails.append(f"calls written as text {as_text}")
    if chat and broken == "malformed":
        fails.append("malformed call")
    if "only_dates" in case and (wrong := dates(reply, case["only_dates"])):
        fails.append(f"wrong date {wrong}")
    stray = chat and not case.get("dates_ok")
    return {"case": case["name"], "chat": chat, "fails": fails, "right": not fails, "actions": actions,
            "broken": broken, "as_text": as_text,
            "ends": Counter(end for name, end in unasked if name in ACTIONS), "reads": [n for n in extra if n not in ACTIONS],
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
    count = lambda end, done: sum(a["ends"][end] for a in done if a["chat"])
    lines = table(["Prompt", "Chat cases with an unsolicited action", "Executed", "Rejected", "Cut off", "Malformed", "Chat cases with an unnecessary read"],
                  [[prompt, f"{sum(bool(a['actions']) for a in done if a['chat'])} of {sum(a['chat'] for a in done)}",
                    *(count(end, done) for end in ("executed", "rejected", "cut", "malformed")), sum(bool(a["reads"]) for a in done if a["chat"])]
                   for prompt, done in answers.items()])
    names = lambda found: ", ".join(found) or "–"
    lines += table(["Prompt", "Calls written as text", "Malformed calls", "Calls cut off"],
                   [[prompt, names(f"{a['case']} ({' '.join(a['as_text'])})" for a in done if a["as_text"]),
                     *(names(a["case"] for a in done if a["broken"] == end) for end in ("malformed", "cut"))] for prompt, done in answers.items()])
    lines += table(["Prompt", "Correct", "Unsolicited actions", "Unnecessary reads", "Replies with stray dates", "Reasoning with stray dates",
                   "Tokens written", "of them reasoning", "Median seconds", "Ended with"], rows)
    groups = list(dict.fromkeys(a["case"].split("/")[0] for a in next(iter(answers.values()))))
    lines += table(["Correct by group", *groups], [[prompt, *(sum(a["right"] for a in done if a["case"].startswith(g + "/")) for g in groups)]
                                                  for prompt, done in answers.items()])
    for old, new in combinations(answers, 2):
        pairs = list(zip(answers[old], answers[new]))
        fixed = [b["case"] for a, b in pairs if b["right"] and not a["right"]]
        broken = [b["case"] for a, b in pairs if a["right"] and not b["right"]]
        fixed, broken = (f"{len(names)}" + (f" ({', '.join(names)})" if names and not pooled else "") for names in (fixed, broken))
        lines.append(f"- {old} → {new}: fixes {fixed}, breaks {broken}")
    return lines + [""]


def report(folder, models, prompts, cases, seed):
    runs = {(m, p): run for m in models for p in prompts if (run := load(folder / f"{m}-{p}-{seed}.jsonl", cases))}
    lines = [f"# Prompt comparison, seed {seed}", ""]
    for model in models:
        done = {p: runs[model, p] for p in prompts if (model, p) in runs}
        if not done:
            continue
        lines += [f"## {model}", "", "Prompt hashes: " + ", ".join(f"{p} `{setup['prompt_sha256'][:8]}`" for p, (setup, _) in done.items()), ""]
        lines += compare({p: answers for p, (_, answers) in done.items()})
        for p, (_, answers) in done.items():
            lines += [f"- {p} {a['case']}: {'; '.join(a['fails'])}" for a in answers if a["fails"]]
            lines += [f"- {p} {a['case']}: stray dates {a['reply_dates']}" for a in answers if a["reply_dates"]]
        lines.append("")
    whole = [m for m in models if all((m, p) in runs for p in prompts)]
    if len(whole) > 1:
        lines += [f"## Together: {', '.join(whole)}", ""] + compare({p: [a for m in whole for a in runs[m, p][1]] for p in prompts}, pooled=True)
    missing = [f"{m} {p}" for m in models for p in prompts if (m, p) not in runs]
    return "\n".join(lines + ([f"Not finished: {', '.join(missing)}"] if missing else []))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--models", default="qwen,gemma,lfm-q2-think", help="names of ModelConfig.kt, comma-separated")
    parser.add_argument("--prompts", default="A,B,C", help="prompts of PromptVariant.kt, comma-separated")
    parser.add_argument("--cases", type=Path, default=CASES, help="the case file")
    parser.add_argument("--out", type=Path, default=OUT, help="the folder for answers and report")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--report", action="store_true", help="only write the report")
    args = parser.parse_args()
    models, prompts = args.models.split(","), args.prompts.split(",")
    cases = [json.loads(line) for line in args.cases.read_text().splitlines() if line.strip() and not line.startswith("#")]
    for model in models if not args.report else []:
        for prompt in prompts:
            print(f"\n{model}, prompt {prompt}", flush=True)
            subprocess.run([sys.executable, ROOT / "evaluation/scripts/laptop_test.py", "--model", model, "--prompt", prompt, "--seed", str(args.seed),
                            "--cases", args.cases, "--out", args.out / f"{model}-{prompt}-{args.seed}.jsonl"], check=True)
    args.out.mkdir(parents=True, exist_ok=True)
    text = report(args.out, models, prompts, cases, args.seed)
    (args.out / f"report-{args.seed}.md").write_text(text)
    print(text)


if __name__ == "__main__":
    main()
