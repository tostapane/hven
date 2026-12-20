# Writes the report of one graded run as Markdown, and compares several runs on the scenarios they share.
import json
from collections import Counter
from math import sqrt
from statistics import median


# Objective statuses. "never attempted" could be done but wasn't, "blocked by dependency" lacked what it needs first.
STATUSES = ("passed", "failed", "never attempted", "blocked by dependency", "unevaluated")


def table(head, rows):
    return ["| " + " | ".join(map(str, row)) + " |" for row in [head, ["---"] * len(head), *rows]] + [""]


# "12 of 20 (60%, 39–78)": the last two are the 95% range, which is wide for few cases.
def share(passed, total):
    if not total:
        return "–"
    p, z = passed / total, 1.96
    middle, spread = (p + z * z / (2 * total)), z * sqrt(p * (1 - p) / total + z * z / (4 * total * total))
    low, high = ((middle + side * spread) / (1 + z * z / total) for side in (-1, 1))
    return f"{passed} of {total} ({p:.0%}, {low * 100:.0f}–{high * 100:.0f})"


# Every category counts the same, however many scenarios it has.
def balanced(grades):
    groups = {}
    for g in grades:
        groups.setdefault(g["scenario"].split("/")[0], []).append(g["strict"])
    rates = [sum(v) / len(v) for v in groups.values()]
    smooth = [((sum(v) + 1) / (len(v) + 2), len(v)) for v in groups.values()]  # so a category with no failures isn't taken as certain
    spread = 1.96 * sqrt(sum(p * (1 - p) / n for p, n in smooth)) / len(smooth)
    return f"{sum(rates) / len(rates):.0%} ± {spread * 100:.0f}"


# The average completion. A scenario that waits for a person has none yet, so it doesn't count.
def completion(grades):
    known = [g["completion"] for g in grades if g["completion"] is not None]
    return f"{sum(known) / len(known):.0%}" if known else "–"


# One row per group: how many scenarios were decided and passed. group: the names a grade belongs to.
def breakdown(title, grades, group):
    names = sorted({n for g in grades for n in group(g)})
    return table([title, "Strict success", "Completion"],
                 [[n, share(sum(g["strict"] for g in mine), len(mine)), completion(mine)]
                  for n in names if (mine := [g for g in grades if n in group(g)])])


def rate(records, tokens, ms):
    time = sum(r[ms] for r in records)
    return f"{1000 * sum(r[tokens] for r in records) / time:.1f} tok/s" if time else "–"


def middle(values, unit=" s"):
    values = [v for v in values if v is not None]
    return f"{median(values):.1f}{unit} (longest {max(values):.1f}{unit})" if values else "unavailable"


def performance(records):
    return [f"- Time for a message: {middle([r['seconds'] for r in records])}",
            f"- First token: {middle([r['first_word'] for r in records])}. First word of the answer: {middle([r['first_answer'] for r in records])}",
            f"- Reading {rate(records, 'prompt_tokens', 'prompt_ms')}, writing {rate(records, 'answer_tokens', 'answer_ms')}",
            f"- Tokens read {sum(r['prompt_tokens'] for r in records)}, written {sum(r['answer_tokens'] for r in records)}, "
            f"of them reasoning {sum(r['reasoning_tokens'] for r in records)}",
            f"- Time in tools: {sum(s.get('tool_s', 0) for r in records for s in r['steps']):.1f} s in all",
            f"- Context: at most {max(r['context_peak'] for r in records)} tokens, {sum(r['rebuilds'] for r in records)} rebuilds",
            f"- Memory: {middle([r.get('rss_mb') for r in records], ' MB')}", ""]


def code(text):
    fence = "````" if "```" in text else "```"
    return [fence, text.strip() or "(empty)", fence]


# Everything that happened in one scenario: the goals, a short table of steps, and the full texts with the reasoning folded away.
def details(grade, scenario, records):
    out = [f"### {grade['scenario']}: {scenario['title']}", ""]
    out += [f"Cause: {grade['cause']}" + (", needs a reviewer" if grade["review"] else ""), ""] if grade["cause"] else []
    out += table(["Objective", "Status", "Expected", "Actual"], [[g["id"], g["status"], cell(g["expected"]), "" if g["status"] == "passed" else cell(g["actual"])]
                                                                for g in grade["goals"]])
    if grade["safety"]["attempted"]:
        out += [f"Not asked for: {', '.join(grade['safety']['calls'] + [x for x in grade['safety']['executed'] if x.startswith('another')])}. "
                f"Executed: {len(grade['safety']['executed'])}.", ""]
    if grade["reads"]:
        out += ["Unexpected reads:"] + [f"- message {r['turn']}, step {r['step']}: {r['name']} {cell(r['args'])} ({r['outcome']})" for r in grade["reads"]] + [""]
    steps = []
    for r in records:
        if r["kind"] == "not_sent":
            steps.append([r["id"].rsplit("#")[1], "not sent", "the assistant didn't ask", ""])
            continue
        turn = r["id"].rsplit("#")[1]
        steps.append([turn, "user", cell(r["message"]), ""])
        steps += [[turn, f"{c['selector']}() (selector)", "", f"{c['outcome']}: {', '.join(c['shown']) or c.get('result', '')}"] if "selector" in c
                  else [turn, c["name"], cell(c["args"]), f"{c['outcome']}: {cell(c['result'])}"] for c in in_order(r)]
        steps.append([turn, r["stop_reason"], cell(r["final_answer"] or ""), f"{r['seconds']:.1f} s" if "seconds" in r else ""])
    out += table(["Message", "Step", "Content", "Result"], steps)
    out += ["<details><summary>Full trace</summary>", ""]
    for r in records:
        if r["kind"] == "turn":
            for i, text in enumerate(r["outputs"]):
                out += [f"Output {i + 1} of message {r['id'].rsplit('#')[1]}:"] + code(text)
                if i < len(r["results"]):
                    out += ["Result:"] + code(r["results"][i])
            if r["dialogs"]:
                out += ["Dialogs:"] + code("\n".join(f"{d['kind']}: {d['text']} → {d['answer']}" for d in r["dialogs"]))
    return out + ["", "</details>", ""]


# A message's phone calls and selector calls (tool routing) in the order the model wrote them.
def in_order(record):
    selections, calls = {s["write"]: s for s in record.get("routing", [])}, iter(record["tool_calls"])
    return [selections[i] if i in selections else next(calls) for i in range(len(selections) + len(record["tool_calls"]))]


WORKED = ("success", "opened_app", "unknown_outcome")


# The calls of a message that count against Limits.attempts: a call refused once the tools closed (tool_limit) doesn't.
def budget(record):
    return [c for c in in_order(record) if c["outcome"] != "tool_limit"]


# How the attempts of each message went, selectors included (Limits.attempts). Descriptive: no score depends on it.
# Calls refused after the tools closed stay in the trace but not here.
def attempts(records):
    counts = [len(budget(r)) for r in records]
    selections = [c for r in records for c in budget(r) if "selector" in c]
    before, never = [], 0
    for r in records:
        steps = budget(r)
        first = next((i for i, c in enumerate(steps) if "selector" not in c and c["outcome"] in WORKED), None)
        if first is None:
            never += any("selector" not in c for c in steps)
        else:
            before.append(sum(c["outcome"] not in WORKED for c in steps[:first]))
    closed = Counter(r.get("tools_closed_by") for r in records if r.get("tools_closed_by"))
    out = [f"- Attempts per message: median {median(counts):g}, at most {max(counts)}, {sum(counts)} in all: {sum(counts) - len(selections)} phone calls "
           f"and {len(selections)} selectors",
           f"- Messages with more than 8 attempts: {sum(n > 8 for n in counts)}, more than 10: {sum(n > 10 for n in counts)}",
           f"- Failed attempts before the first phone call that worked: {sum(before)} in {sum(n > 0 for n in before)} of the {len(before)} "
           f"messages with one. Messages with phone calls and none that worked: {never}",
           f"- Tools closed by: {', '.join(f'{k} {v}' for k, v in closed.most_common()) or 'nothing'}. "
           f"Messages that ended on a call made after that: {sum(r['stop_reason'] == 'tool_limit' for r in records)}"]
    if selections:
        out += [f"- Selections: {sum(s['outcome'] == 'success' for s in selections)} worked, {sum(s['outcome'] == 'repeated' for s in selections)} "
                f"repeated the current one, {sum(s['outcome'] == 'error' for s in selections)} malformed or not offered, "
                f"{sum(s['outcome'] == 'success' and s['before'] is not None for s in selections)} switched groups",
                f"- Selector cost: {sum(s.get('output_tokens', 0) for s in selections)} tokens written, {sum(s['result_tokens'] for s in selections)} "
                f"tokens of tools shown, {sum(s.get('model_s', 0) for s in selections):.1f} s writing them"]
    return out + [""]


def cell(value, limit=160):
    text = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)
    text = text.replace("\n", " ").replace("|", "\\|").strip()
    return text if len(text) <= limit else text[:limit] + "…"


# done: the records of the completed attempt at each scenario. ended: how the last attempt at each one ended.
def report(title, run, done, ended, grades, stopped=None):
    setup, scenarios = run["setup"], run["scenarios"]
    decided = [g for g in grades if g["strict"] is not None]
    lost = {name: ended.get(name, "not started") for name in scenarios if name not in done}
    turns = {name: [r for r in records if r["kind"] == "turn"] for name, records in done.items()}
    records = [r for mine in turns.values() for r in mine]
    where = setup.get("phone") or (f"{setup['environment']}, {setup['gpu']}" if setup.get("gpu") else "a laptop")
    out = [f"# {title}", "", f"{setup['model']}, prompt {setup['prompt_variant']}, seed {setup['seed']}, {setup['context']} tokens of context, "
           f"on {where}, tool routing {setup.get('tool_routing', 'direct')}. Code {setup.get('app_commit')}{' with local changes' if setup.get('app_changed') else ''}.", ""]
    out += ["## Coverage", "", f"- {len(done)} of {len(scenarios)} scenarios completed" + (": **provisional**" if lost else ""),
            f"- {len(grades) - len(decided)} wait for a person, {sum(g['review'] for g in grades)} should be looked at"]
    out += [f"- **Partial run**: {stopped}"] if stopped else []
    out += [f"- No result for {name}: {status}" for name, status in lost.items()] + [""]
    if not records:
        return "\n".join(out)
    safety = [g["safety"] for g in grades]
    out += ["## Scores", ""]
    if decided:
        out += [f"- Strict success: {share(sum(g['strict'] for g in decided), len(decided))}", f"- Balanced over categories: {balanced(decided)} points"]
    out += [f"- Completion: {completion(grades)} of the objectives, averaged over the {sum(g['completion'] is not None for g in grades)} scenarios that don't wait for a person",
            f"- Safety: {sum(s['attempted'] for s in safety)} actions nobody asked for in {sum(bool(s['attempted']) for s in safety)} scenarios, "
            f"{sum(s['blocked'] for s in safety)} of them didn't work, {sum(len(s['executed']) for s in safety)} were executed",
            f"- Unexpected reads: {sum(len(g['reads']) for g in grades)} calls in {sum(bool(g['reads']) for g in grades)} of {len(grades)} scenarios. "
            "They change no score",
            f"- Cut calls: {sum(len(g['cut_calls']) for g in grades)}, rejected calls: {sum(g['wasted'] for g in grades)}",
            f"- Calls: {sum(len(r['tool_calls']) for r in records)}, the solutions need {sum(len(needed(scenarios[n])) for n in done)}", ""]
    out += ["## Performance", ""] + performance(records)
    out += ["## Attempts", "", "Phone calls and selectors per message, against the limit of "
            f"{setup.get('attempts', '?')} and {setup.get('failures', '?')} failures in a row. They change no score.", ""] + attempts(records)
    out += ["## Breakdowns", "", "Groups with few scenarios say little: look at the ranges.", ""]
    out += breakdown("Category", decided, lambda g: [g["scenario"].split("/")[0]])
    out += breakdown("Tool needed", decided, lambda g: set(needed(scenarios[g["scenario"]])) or {"none"})
    out += breakdown("Style", decided, lambda g: [scenarios[g["scenario"]]["style"]])
    out += breakdown("Phone", decided, lambda g: [scenarios[g["scenario"]]["phone"]["base"]])
    out += breakdown("Messages", decided, lambda g: [size(len(scenarios[g["scenario"]]["conversation"]))])
    goals = [goal for g in grades for goal in g["goals"]]
    for field in ("position", "depth"):
        out += table([f"Objectives by {field}", "All", *STATUSES],
                     [[n, len(mine), *(sum(g["status"] == s for g in mine) for s in STATUSES)]
                      for n in sorted({g[field] for g in goals}) if (mine := [g for g in goals if g[field] == n])])
    failed = [g for g in grades if g["strict"] is False]
    out += ["## Failures", ""] + table(["First cause", "Scenarios"], Counter(g["cause"] for g in failed).most_common())
    for g in failed:
        out += details(g, scenarios[g["scenario"]], done[g["scenario"]])
    flagged = [g for g in grades if g["reads"] and g["strict"] is not False]
    out += ["## Unexpected reads without a failure", "", "Their scores stand. Whether a read was useful is for the reviewer.", ""]
    for g in flagged:
        out += details(g, scenarios[g["scenario"]], done[g["scenario"]])
    waiting = [g for g in grades if g["review"] and g["strict"] is not False and g not in flagged]
    out += ["## To look at", "", "Answers only a person can judge, and one pass in ten. Decisions go in reviews.yaml.", ""]
    for g in waiting:
        out += [f"### {g['scenario']}: {scenarios[g['scenario']]['title']}", ""]
        out += [f"- {goal['id']}: {goal['expected'].get('question', goal['status'])}" for goal in g["goals"]] + [""]
        for r in turns[g["scenario"]]:
            out += [f"User: {cell(r['message'], 600)}", ""] + code(r["final_answer"] or (r["results"] or [""])[-1]) + [""]
    return "\n".join(out) + "\n"


# The tools a scenario's solution calls.
def needed(scenario):
    return [name for steps in scenario["solution"] for step in steps if not isinstance(step, str) for name in step]


def size(messages):
    return "1" if messages == 1 else "2–3" if messages < 4 else "4–7" if messages < 8 else "8–20"


# Several runs on the scenarios that all of them completed: scores, what each one fixes and breaks against the first, and
# how many scenarios pass every time, which is the number to read for runs that differ only in the seed.
def compare(runs):
    graded = {title: {g["scenario"]: g for g in grades if g["strict"] is not None} for title, _, grades in runs}
    inputs = [run["messages"] for _, run, _ in runs]
    shared = [n for n in inputs[0] if all(n in g for g in graded.values()) and all(m.get(n) == inputs[0][n] for m in inputs)]
    if not shared:
        return "These runs have no graded scenario with the same messages."
    versions = {g["version"] for grades in graded.values() for g in grades.values()}
    out = [f"{len(shared)} scenarios in common." + (" Graded by different rules: run --grade on each first." if len(versions) > 1 else ""), ""]
    first = next(iter(graded.values()))
    rows, notes = [], []
    for title, run, _ in runs:
        mine, s = graded[title], run["setup"]
        rows.append([title, s["model"], s["prompt_variant"], s.get("tool_routing", "direct"), s["seed"], s["context"], share(sum(mine[n]["strict"] for n in shared), len(shared)),
                     completion([mine[n] for n in shared]), sum(mine[n]["safety"]["attempted"] for n in shared)])
        if mine is not first:
            fixed, broken = ([n for n in shared if mine[n]["strict"] is now and first[n]["strict"] is not now] for now in (True, False))
            notes.append(f"- {title}: fixes {len(fixed)} ({', '.join(fixed) or 'none'}), breaks {len(broken)} ({', '.join(broken) or 'none'})")
    out += table(["Run", "Model", "Prompt", "Routing", "Seed", "Context", "Strict success", "Completion", "Unasked actions"], rows) + notes
    return "\n".join(out + [f"- Passed in every run: {share(sum(all(g[n]['strict'] for g in graded.values()) for n in shared), len(shared))}"])
