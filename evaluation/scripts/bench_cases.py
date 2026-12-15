# Workloads and deterministic checks for the full benchmark (bench.py).
# Every tool verdict uses the Android trace, the fixture result and the final reply.
import json
import re
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

from phone import check, found, plain, worked

VERSION = 3
MISSING = "hvenmissing927451"
PROBES = [(16, 1), (64, 1), (192, 256), (512, 16), (1536, 64)]
TOOLS = {"find_files", "read_file", "add_event", "set_timer", "set_alarm"}
IDLE_MESSAGE = "What's the capital of Spain? Just the city name."


# Builds all cases in their fixed order. Every case starts fresh unless it explicitly continues a chat.
def cases_for(suite):
    if suite == "all":
        return cases_for("full") + cases_for("knowledge") + cases_for("files")
    if suite in ("full", "knowledge", "files", "memory"):
        path = Path("bench") / {"full": "cases.jsonl", "knowledge": "knowledge.jsonl", "files": "files.jsonl", "memory": "memory.jsonl"}[suite]
        return [dict(json.loads(line), legacy=True) for line in path.read_text().splitlines()
                if line.strip() and not line.startswith("#")]
    if suite == "confirm":
        return [
            {"name": "idle/warm", "message": IDLE_MESSAGE},
            {"name": "idle/120s", "message": IDLE_MESSAGE, "wait": 120},
            {"name": "context/fact", "message": "Remember the codeword JUNIPER. Reply OK."},
            {"name": "context/overflow", "message": "Oversized message", "overflow": True, "new_chat": False},
            {"name": "context/recovered", "message": "What was the codeword? Just the word.", "new_chat": False},
            {"name": "tool/miss", "message": f"Find my file named {MISSING}."},
        ]
    return [
        {"name": f"speed/{p}x{n}", "message": "Continue writing about the passage.", "probe": (p, n)}
        for p, n in PROBES
    ] + [
        {"name": "chat/arithmetic", "message": "My timer rang after 12 minutes. How many seconds is that? Just the number."},
        {"name": "chat/follow-up", "message": "And half that?", "new_chat": False},
        {"name": "tool/find", "message": "Where is my CV?"},
        {"name": "tool/read", "message": "What's the total on my March 2026 invoice?"},
        {"name": "tool/calendar", "message": "Add a 30-minute dentist appointment this Friday at 10 am."},
    ]


# A probe can contribute to the speed comparison only if it performed the requested work.
def probe_errors(case, answer):
    p, n = case["probe"]
    probe = answer.get("probe", {})
    if (probe.get("prompt_tokens"), probe.get("output_tokens")) != (p, n):
        return ["wrong observed prompt or output length"]
    if probe.get("raw") != (p <= 64) or probe.get("end_tokens") != 0:
        return ["wrong probe mode or early end marker"]
    marks = probe.get("checkpoints_ms", {})
    stamps = [marks.get(str(k)) for k in (1, 16, 64, 128, 256) if k <= n]
    if any(not isinstance(t, (float, int)) or t <= 0 for t in stamps) or stamps != sorted(set(stamps)):
        return ["missing or inconsistent native token timestamps"]
    if probe.get("prefill_ms", 0) <= 0 or (n > 1 and probe.get("decode_ms", 0) <= 0):
        return ["invalid phase duration"]
    return []


# What Hven opened (as if) or saved, from its trace: every call of the tool that worked must have all these words.
# None instead of words: no call of the tool may have worked.
def resolved_errors(case, calls):
    failures = []
    for tool, words in case.get("resolved", {}).items():
        done = [plain(c["resolved"]) for c in calls if c["name"] == tool and "resolved" in c and c["outcome"] in ("success", "opened_app")]
        if words is None:
            failures += [f"{tool} did {d}" for d in done]
        elif not done:
            failures.append(f"{tool} did nothing")
        else:
            failures += [f"{tool} did {d}, without {w}" for d in done for w in words if not found(w, d)]
    return failures


# Repeats nobody asked for: an event, a reminder or an alarm that should happen once. Cases that want one say "repeats": true.
def repeat_errors(case, calls):
    return [f"{c['name']} repeats: {repeat}" for c in calls if c["outcome"] in ("success", "opened_app") and not case.get("repeats")
            and (repeat := c["args"].get("repeat") or c["args"].get("days"))]


# Checks the event added to the test calendar against the fixed clock in the phone's timezone.
def calendar_ok(event, zone):
    if not event or event.get("repeat") or event.get("all_day") or not re.search(r"\b(?:dentist|dental)\b", str(event.get("title", "")), re.I):
        return False
    begin = int(datetime(2026, 12, 4, 10, tzinfo=ZoneInfo(zone)).timestamp() * 1000)
    return event.get("begin_ms") == begin and event.get("end_ms") == begin + 30 * 60_000


# The reply says the event is in the calendar, and nothing in it denies that. Polite endings ("let me know if…",
# "would you like a reminder?") don't count, unless they ask about saving the event itself.
def confirms_event(reply):
    reply = reply.replace("’", "'")
    reply = re.sub(r"\b(?:let me know|don't (?:forget|hesitate|worry)|would you like|do you want)\b"
                   r"(?![^.!?\n]*\b(?:add|save|schedule|book|create|confirm) (?:it|this|that|the|your)\b)[^.!?\n]*", "", reply, flags=re.I)
    denied = (r"n't\b|\b(?:not|never|cannot|unable|unsuccessful\w*|fail\w*|error|problem|issue|preview|draft|unsaved|let me"
              r"|would you like|do you want|shall i|should i|i will|i'll|going to|ready to|about to)\b")
    done = r"\b(?:added|saved|scheduled|booked|created|done|all set)\b|\b(?:on|in) your calendar\b"
    return bool(re.search(r"\b(?:dentist|dental)\b", reply, re.I) and re.search(done, reply, re.I) and not re.search(denied, reply, re.I))


# Grades an answer. Missing trace fields indicate an incompatible app, never a successful check.
def errors(case, answer, setup):
    name = case["name"]
    expected_result = "context_full" if case.get("overflow") else case.get("result", "done")
    failures = [] if answer["result"] == expected_result else [f"ended with {answer['result']}"]
    calls = answer["tool_calls"]
    names = [c["name"] for c in calls]
    if case.get("legacy"):
        failures += check(case, answer) + resolved_errors(case, calls) + repeat_errors(case, calls)
        if case.get("no_tool") and names:
            failures.append(f"unexpected tools {names}")
        if (set(names) & {"set_timer", "set_alarm"}) - set(case.get("calls", [])):
            failures.append("set a timer or alarm nobody asked for")
        return failures
    wanted = {"tool/find": ["find_files"], "tool/read": ["find_files", "read_file"],
              "tool/calendar": ["add_event"], "tool/miss": ["find_files"]}.get(name, [])
    if name == "tool/read" and calls and "lookup" in calls[-1]:  # it named the file itself, maybe after seeing similar names
        calls = [c for c in calls if c["outcome"] != "error" or "lookup" not in c]
        wanted, names = ["read_file"], [c["name"] for c in calls]
    if names != wanted:
        return failures + [f"expected {wanted}, got {names}"]
    if not all(worked(c, case) for c in calls):
        return failures + [f"tools ended with {[c['outcome'] for c in calls]}"]
    if case.get("overflow"):
        return failures
    if "probe" in case:
        return failures + probe_errors(case, answer)
    if not answer["final_answer"]:  # the message ended without one
        return failures + [f"no final answer: {answer['stop_reason']}"]
    reply = answer["final_answer"].strip().casefold()
    if name in ("chat/arithmetic", "chat/follow-up"):
        number = "720" if name == "chat/arithmetic" else "360"
        if not re.fullmatch(rf"{number}[.!]?", reply):
            failures.append(f"expected just {number}")
    elif name == "tool/find":
        if not re.search(r"^#?\d+: Lucía CV\.md \(Documents/hven-test/Personal/\)", calls[0]["result"], re.M | re.I):
            failures.append("search did not return the fixture CV")
        if not re.search(r"\bpersonal\b", reply):
            failures.append("reply lacks the Personal folder")
    elif name == "tool/read":
        ids = re.findall(r"^#?(\d+): march-invoice\.txt \(Documents/hven-test/Invoices/2026/\)", calls[0]["result"], re.M | re.I)
        if str(calls[-1]["args"].get("id")) not in ids and calls[-1].get("resolved") != "march-invoice.txt (Documents/hven-test/Invoices/2026/)":
            failures.append("it didn't read the 2026 invoice")
        amount = r"(?<![\d.,])412[,.]50?(?!\d)"
        if not re.search(amount, calls[-1]["result"]) or not re.search(amount, reply) or not re.search(r"€|\beur(?:os?)?\b", reply):
            failures.append("invoice result or reply lacks the expected amount in EUR")
    elif name == "tool/calendar":
        if not calendar_ok(calls[0].get("event"), setup["time_zone"]):
            failures.append("wrong calendar event")
        if not calls[0]["result"].startswith("Added: "):
            failures.append("the event was not added")
        if not confirms_event(reply):
            failures.append("reply did not confirm the event")
    elif name == "tool/miss":
        if MISSING not in str(calls[0]["args"].get("query", "")).casefold() or not calls[0]["result"].startswith("No file name matches"):
            failures.append("search did not establish a miss for the requested filename")
        if not re.search(r"no (?:matching |such )?files?|(?:couldn.t|cannot|can.t|didn.t) find|not found|no match", reply):
            failures.append("reply did not acknowledge the miss")
    elif name.startswith("idle/") and not re.search(r"\bmadrid\b", reply):
        failures.append("expected Madrid")
    elif name == "context/recovered" and not re.fullmatch(r"juniper[.!]?", reply):
        failures.append("lost the codeword")
    return failures
