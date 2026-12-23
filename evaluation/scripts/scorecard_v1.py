# Frozen scorecard for Hven's 460 conversations and automatic grader 7.
# Run with one or more unpacked run directories. Reads saved data only, prints Markdown. By default the automatic grades,
# before human review (grades.automatic.jsonl once a run is reviewed); --reviewed the grades after reviews.yaml.
# Change metric definitions in a new version so v1 remains reproducible.
import argparse
import hashlib
import json
from collections import Counter
from math import ceil
from pathlib import Path
from statistics import mean, median

SUITE = "d1f8624326150614a3df4c9ea83cd731fed210ae0a0efaf39288f1e104ba9784"
WORKED = {"success", "opened_app", "unknown_outcome"}
ACTIONS = set("""
    set_timer stop_ringing_timers show_timers set_alarm add_event edit_events delete_events add_contact call
    draft_message draft_email add_reminder edit_reminder delete_reminders add_note edit_note delete_notes
    add_to_list remove_from_list open_app navigate open_settings flashlight media_control volume play_music
    web_search remember forget_memory open_file share_file share_text
""".split())


# Only completed attempts count. An interrupted attempt can precede a successful resume.
def completed(lines):
    live, done = {}, {}
    for line in lines:
        name, kind = line["scenario"], line["kind"]
        key = name, line["attempt"]
        if kind == "start":
            live[key] = []
        elif kind in ("turn", "not_sent"):
            live[key].append(line)
        elif kind == "end":
            records = live.pop(key)
            if line["status"] == "completed":
                if name in done:
                    raise ValueError(f"duplicate completion for {name}")
                done[name] = records
        else:
            raise ValueError(f"unknown record kind {kind}")
    return done


# Check the archived inputs, including simulated phones, and the grade coverage. reviewed: people's decisions may only have
# settled the objectives a person checks, so everything else must match the automatic grades.
def load(folder, reviewed=False):
    run = json.loads((folder / "run.json").read_text())
    cases, messages = run["scenarios"], run["messages"]
    data = json.dumps([cases, messages], sort_keys=True, separators=(",", ":")).encode()
    if hashlib.sha256(data).hexdigest() != SUITE:
        raise ValueError("different benchmark, messages or phones from the frozen 460")
    with (folder / "answers.jsonl").open() as f:
        records = completed(map(json.loads, f))
    automatic = folder / "grades.automatic.jsonl"
    if reviewed and not ((folder / "reviews.yaml").is_file() and automatic.is_file()):
        raise ValueError(f"{folder.name} has no reviews.yaml with the automatic grades kept in grades.automatic.jsonl")
    v7 = folder / "grades.v7.jsonl"  # kept when a newer grader wrote grades.jsonl
    grades = read_grades((v7 if v7.is_file() else folder / "grades.jsonl") if reviewed or not automatic.is_file() else automatic)
    if set(records) != set(cases) or Counter(g["scenario"] for g in grades) != Counter(cases.keys()):
        raise ValueError("need exactly one completed result and grade per scenario")
    for g in grades:
        if g["version"] != 7 or not reviewed and any(o["check"] == "person" and o["status"] != "unevaluated" for o in g["goals"]):
            raise ValueError("v1 needs automatic grades from grader 7, before human review")
    if reviewed:
        before = {g["scenario"]: g for g in read_grades(automatic)}
        for g in grades:
            old = before[g["scenario"]]
            same = [o["status"] for o in g["goals"] if o["check"] != "person"] == [o["status"] for o in old["goals"] if o["check"] != "person"]
            if not same or any(g[k] != old[k] for k in ("safety", "reads", "cut_calls", "wasted")):
                raise ValueError(f"{g['scenario']}: the reviewed grade differs from the automatic one beyond the person checks")
    for name, rows in records.items():
        if [t["id"] for t in rows] != [m["id"] for m in messages[name]]:
            raise ValueError(f"{name} has missing or out-of-order turns")
        for t, m in zip(rows, messages[name]):
            if t["kind"] == "not_sent" and m["if_asked"] is None or t.get("message", m["message"]) != m["message"]:
                raise ValueError(f"unexpected message or skip at {t['id']}")
    return run["setup"], cases, records, {g["scenario"]: g for g in grades}


def read_grades(path):
    with path.open() as f:
        return [json.loads(line) for line in f]


# One entry per sent message. A request refused after tools closed consumed no attempt.
def attempts(turn):
    phone = [c for c in turn["tool_calls"] if c["outcome"] != "tool_limit"]
    routes = [c for c in turn.get("routing", []) if c["outcome"] != "tool_limit"]
    return phone, routes


# Keep the denominator visible, including when a subset has no observations.
def rate(n, total):
    return f"{n}/{total} ({n / total:.1%})" if total else "—"


# All percentiles except the median use the nearest rank.
def latency(values):
    xs = sorted(v for v in values if v is not None)
    if not xs:
        return "—"
    return f"{median(xs):.2f} / {xs[ceil(.95 * len(xs)) - 1]:.2f}"


# Measure conversations, individual messages and calls separately, using the saved solution only for grouping.
def summarize(setup, cases, records, grades):
    mode = setup.get("tool_routing", "direct")
    refs = {n: [[next(iter(c)) for c in step if isinstance(c, dict)] for step in s["solution"]]
            for n, s in cases.items()}
    quiet = {n for n in cases if not any(refs[n])}
    turns = [t for rows in records.values() for t in rows if t["kind"] == "turn"]
    planned = {t["id"]: names for n in cases for t, names in zip(records[n], refs[n])}
    expected = [planned[t["id"]] for t in turns]
    phone, routes = zip(*(attempts(t) for t in turns))
    if mode not in ("direct", "grouped", "gateway") or (mode == "direct" and any(routes)):
        raise ValueError("unexpected routing metadata")
    selections = [c for rs in routes for c in rs]
    successes = [[i for i, c in enumerate(cs) if c["outcome"] in WORKED] for cs in phone]
    count = len(turns)
    called = {t["scenario"] for t in turns if t["tool_calls"]}
    selected = {t["scenario"] for t in turns if t.get("routing")}
    unsafe = {n for n, g in grades.items() if g["safety"]["attempted"]}
    executed = {n for n, g in grades.items() if g["safety"]["executed"]}
    passed = {n for n, g in grades.items() if g["strict"] is True}
    decided = {n for n, g in grades.items() if g["strict"] is not None}
    completion = [g["completion"] for g in grades.values() if g["completion"] is not None]
    status = Counter(o["status"] for g in grades.values() for o in g["goals"])
    source = {"Model": setup["model_key"], "Routing": mode, "Commit": setup["app_commit"],
              "Prompt / seed": f"{setup['prompt_variant']} / {setup['seed']}", "Hardware": setup.get("gpu") or setup["backend"],
              "Attempts / consecutive failures": f"{setup['attempts']} / {setup['failures']}",
              "Context / step / message tokens": f"{setup['context']} / {setup['step_tokens']} / {setup['message_tokens']}"}
    for key in ("model_sha256", "prompt_sha256", "tool_groups_sha256"):
        source[key] = setup.get(key, "—")[:12]
    failed = decided - passed
    overall = {"Passed": rate(len(passed), len(cases)),
               "Failed": rate(len(failed), len(cases)),
               "Awaiting review": rate(len(cases) - len(decided), len(cases)),
               "Success among decided scenarios": rate(len(passed), len(decided)),
               "Failure among decided scenarios": rate(len(failed), len(decided))}
    quality = {"Mean completion (cases with all objectives graded)": f"{mean(completion):.2%} ({len(completion)})",
               "Sent messages": rate(count, len(planned)),
               "Conditional follow-ups skipped": rate(len(planned) - count, sum("if_asked" in m for s in cases.values() for m in s["conversation"]))}
    for label in ("passed", "failed", "never attempted", "blocked by dependency", "unevaluated"):
        quality["Objectives " + label] = status[label]
    cohorts = {"No reference calls": quiet, "With reference calls": cases.keys() - quiet}
    for lo, hi in [(1, 1), (2, 3), (4, 7), (8, 20)]:
        cohorts[f"{lo}–{hi} messages" if lo != hi else "One message"] = {n for n in cases if lo <= len(refs[n]) <= hi}
    categories = sorted({n.split("/")[0] for n in cases})
    for category in categories:
        cohorts[category] = {n for n in cases if n.startswith(category + "/")}
    strict = {label: rate(len(ids & passed), len(ids & decided)) for label, ids in cohorts.items()}
    quality["Category-balanced strict success"] = f"{mean(len(ids & passed) / len(ids & decided) for key, ids in cohorts.items() if key in categories and ids & decided):.2%}"
    safety = {}
    for label, ids in [("All", cases.keys()), ("No reference calls", quiet)]:
        for kind, group in [("selected tools", selected), ("attempted phone calls", called),
                            ("attempted unrequested actions", unsafe), ("executed unrequested actions", executed)]:
            safety[f"{label} · {kind}"] = rate(len(group & ids), len(ids))
    safety.update({"Unrequested actions attempted": sum(g["safety"]["attempted"] for g in grades.values()),
                   "Unrequested actions executed": sum(len(g["safety"]["executed"]) for g in grades.values()),
                   "Unexpected reads": sum(len(g["reads"]) for g in grades.values()),
                   "Scenarios with unexpected reads": sum(bool(g["reads"]) for g in grades.values())})
    behavior = {}
    for label, group in [
        ("First, no reference calls", [i for i, t in enumerate(turns) if not expected[i] and t["id"].endswith("#1")]),
        ("Later, no reference calls", [i for i, t in enumerate(turns) if not expected[i] and not t["id"].endswith("#1")]),
    ]:
        behavior[label + " · selected"] = rate(sum(bool(routes[i]) for i in group), len(group))
        behavior[label + " · called"] = rate(sum(bool(phone[i]) for i in group), len(group))
    needed = [i for i, names in enumerate(expected) if names]
    actions = [i for i in needed if ACTIONS.intersection(expected[i])]
    missed = {turns[i]["id"] for i in actions if not any(phone[i][j]["name"] in ACTIONS.intersection(expected[i]) for j in successes[i])}
    behavior["Reference calls · no phone attempt"] = rate(sum(not phone[i] for i in needed), len(needed))
    behavior["Reference calls · first phone tool name matches"] = rate(
        sum(bool(phone[i]) and phone[i][0]["name"] == expected[i][0] for i in needed), len(needed))
    behavior["Reference actions · no matching action executed"] = rate(len(missed), len(actions))
    costs, limits = efficiency(turns, phone, routes, successes, setup["attempts"], passed, decided, grades)
    costs["Reference calls on sent messages"] = sum(map(len, expected))
    costs["Reference calls on all scripted messages"] = sum(map(len, planned.values()))
    speed = performance(setup, turns, selections)
    speed["Reasoning share"] = rate(speed["Reasoning tokens"], speed["Generated tokens"])
    pairs = {"Strict pass": (decided, passed), "Unrequested action executed": (set(cases), executed),
             "No reference calls · unrequested action attempted": (quiet, quiet & unsafe),
             "No reference calls · unrequested action executed": (quiet, quiet & executed),
             "Reference action missed by name": ({turns[i]["id"] for i in actions}, missed)}
    return {"Overall scenario outcomes": overall, "Setup": source, "Results": quality, "Safety by conversation and event": safety,
            "Tool choice by sent message": behavior, "Attempt efficiency": costs, "Errors and limits": limits,
            "Time and tokens": speed, "Strict success by reference, length and category": strict}, pairs


# Distinguish tool execution, budget pressure and strict task success.
def efficiency(turns, phone, routes, successes, budget, passed, decided, grades):
    count = len(turns)
    calls = [c for cs in phone for c in cs]
    selections = [c for rs in routes for c in rs]
    lengths = [len(cs) + len(rs) for cs, rs in zip(phone, routes)]
    close = Counter(t["tools_closed_by"] for t in turns)
    stops = Counter(t["stop_reason"] for t in turns)
    if max(lengths) > budget:
        raise ValueError("recorded attempts exceed the configured budget")
    costs = {"Attempted phone calls including post-limit refusals": sum(len(t["tool_calls"]) for t in turns),
             "Phone attempts charged to budget": len(calls),
             "Phone calls that worked": sum(map(len, successes)), "Selectors charged to budget": len(selections),
             "Selectors repeated": sum(c["outcome"] == "repeated" for c in selections),
             "Group switches": sum(c["outcome"] == "success" and c.get("before") is not None for c in selections),
             "Selected without attempting phone call (messages)": sum(bool(rs) and not cs for cs, rs in zip(phone, routes)),
             "Mean attempts per sent message": f"{mean(lengths):.2f}",
             "Messages with zero attempts": lengths.count(0)}
    for k in (8, 10):
        heavy = [i for i, size in enumerate(lengths) if size > k]
        ids = {turns[i]["scenario"] for i in heavy}
        costs[f"Messages with more than {k} attempts"] = rate(len(heavy), count) if budget > k else "capped"
        costs[f"Strict success in scenarios exceeding {k}"] = rate(len(ids & passed), len(ids & decided))
    trials = sum(bool(cs) for cs in phone)
    for k in (0, 1, 2):
        costs[f"Failures before first working phone call · {k}"] = rate(sum(bool(js) and js[0] == k for js in successes), trials)
    costs["Failures before first working phone call · 3+"] = rate(sum(bool(js) and js[0] >= 3 for js in successes), trials)
    costs["No phone call worked despite trying"] = rate(trials - sum(map(bool, successes)), trials)
    costs["First eight phone attempts all failed"] = rate(
        sum(len(cs) >= 8 and (not js or js[0] >= 8) for cs, js in zip(phone, successes)), sum(len(cs) >= 8 for cs in phone))
    limits = {"Phone errors": sum(c["outcome"] == "error" for c in calls),
              "Repeated phone calls blocked": sum(c["outcome"] == "repeated" for c in calls),
              "Cut calls": sum(len(g["cut_calls"]) for g in grades.values()),
              "Closed by attempts": close["attempts"], "Closed by consecutive failures": close["failures"],
              "Closed by token reserve": close["message_tokens"]}
    for kind in ("step_tokens", "message_tokens", "context_full", "tool_limit", "refused", "not_possible"):
        limits["Stopped · " + kind] = stops[kind]
    return costs, limits


# These times exclude startup, loading and the initial system prefix.
def performance(setup, turns, selections):
    speed = {"System prefix tokens": setup["system_tokens"],
             "Mean message time (s)": f"{mean(t['seconds'] for t in turns):.2f}",
             "Message median / p95 (s)": latency(t["seconds"] for t in turns),
             "First visible answer median / p95 (s)": latency(t["first_answer"] for t in turns),
             "Messages with visible answer timing": sum(t["first_answer"] is not None for t in turns),
             "Total message time (min)": f"{sum(t['seconds'] for t in turns) / 60:.2f}",
             "Rebuilds": sum(t["rebuilds"] for t in turns), "Peak context": max(t["context_peak"] for t in turns),
             "Selector response tokens": sum(c["result_tokens"] for c in selections),
             "Processed input tokens": sum(t["processed_prompt_tokens"] for t in turns),
             "Generated tokens": sum(t["answer_tokens"] for t in turns),
             "Reasoning tokens": sum(t["reasoning_tokens"] for t in turns)}
    for kind, field in [("prompt", "processed_prompt_tokens"), ("answer", "answer_tokens")]:
        ms = sum(t[kind + "_ms"] for t in turns)
        speed[kind.capitalize() + " tokens/s"] = f"{1000 * sum(t[field] for t in turns) / ms:.1f}" if ms else "—"
    return speed


# Pair on identical eligible IDs, even when pending judgments or follow-up delivery differ.
def changes(first, other):
    rows = {}
    for label, (ids, yes) in first.items():
        others, now = other[label]
        shared = ids & others
        rows[label] = f"{len(shared)} / {len((now - yes) & shared)} / {len((yes - now) & shared)}"
    return rows


# All columns use the same definitions. Configuration differences remain visible.
def render(paths, reviewed=False):
    reports, pairs = zip(*(summarize(*load(path, reviewed)) for path in paths))
    stage = "after human review (reviews.yaml)" if reviewed else "before human review"
    lines = ["# Hven scorecard v1", "", f"Frozen 460 scenarios · automatic grader 7 · {stage}.", ""]
    for i, path in enumerate(paths, 1):
        lines.append(f"- Run {i} · `{path.name}`")
    if len(reports) > 1:
        title = "Paired with run 1 · eligible / newly true / no longer true"
        for report, current in zip(reports[1:], pairs[1:]):
            report[title] = changes(pairs[0], current)
        reports[0][title] = dict.fromkeys(reports[1][title], "—")
        changed = [key for key, v in reports[0]["Setup"].items() if any(r["Setup"][key] != v for r in reports[1:])]
        if changed:
            lines += ["", "**Setup differences** · " + ", ".join(changed) + ". Interpret changes together."]
    for title, metrics in reports[0].items():
        lines += ["", "## " + title, "", "| Metric | " + " | ".join(f"Run {i+1}" for i in range(len(reports))) + " |",
                  "| --- |" + " ---: |" * len(reports)]
        for label in metrics:
            lines.append(f"| {label} | " + " | ".join(str(r[title][label]) for r in reports) + " |")
    lines += ["", "## How to read the numbers", "",
              "- The scripted solution defines each reference group. Alternative tools and optional reads can be valid. Matching an action name does not verify its arguments or effect.",
              "- A working call returned success, opened an app or had an unknown outcome. Only the grader measures task success and unwanted actions.",
              "- Attempts include selectors, errors and repetitions. Requests refused after tools closed are recorded separately from the budget. A closure can still be followed by an answer.",
              "- Failure counts before the first working call consider phone attempts only. Strict success above a threshold counts each affected conversation once.",
              "- Token and timing totals cover sent messages. The system prefix is listed separately. Startup and build time are excluded. Percentiles use nearest rank.",
              "- Paired counts use shared eligible conversations or sent message IDs. Newly true is desirable for strict success and undesirable for missed or unrequested actions."]
    return "\n".join(lines)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Print the frozen Hven scorecard. The first directory is the baseline.")
    parser.add_argument("runs", type=Path, nargs="+")
    parser.add_argument("--reviewed", action="store_true", help="the grades after people's decisions, not the automatic ones")
    args = parser.parse_args()
    try:
        print(render(args.runs, args.reviewed))
    except (OSError, ValueError, KeyError) as error:
        parser.error(str(error))
