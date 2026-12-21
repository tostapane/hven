# Talking to Hven on the phone over adb (debug build): sends a test message, waits for the answer, checks it and
# formats it for a report. Shared by speed_test.py, quality_test.py, bench.py and fingerprint.py. Standard library only.
import json
import os
import re
import shlex
import subprocess
import time
from pathlib import Path

ADB = os.environ.get("ADB", str(Path.home() / "Android/Sdk/platform-tools/adb"))
APP = "io.github.tostapane.hven"
ANSWERS = f"/sdcard/Android/data/{APP}/files/test-answers.jsonl"


# Runs an adb command and returns what it printed.
def adb(*args):
    return subprocess.run([ADB, *args], capture_output=True, text=True, errors="replace", check=True).stdout


# Every answer the app has logged so far, oldest first.
def answers():
    return adb("shell", f"cat {ANSWERS} 2>/dev/null || true").splitlines()


# With the screen off or locked Android freezes or slows Hven, so either stops the run.
def check_awake():
    if "mWakefulness=Awake" not in adb("shell", "dumpsys power"):
        raise RuntimeError("the phone's screen is off: plug it in (stay awake) or set a long screen timeout")
    if "isKeyguardShowing=true" in adb("shell", "dumpsys window"):
        raise RuntimeError("the phone is locked: unlock it (behind the lock screen Hven only gets the slow cores)")


# Android's own setting for staying awake while charging, as a number or "null". Read it before changing it, to put it back.
def awake_setting():
    setting = adb("shell", "settings get global stay_on_while_plugged_in").strip()
    if setting != "null" and not setting.isdigit():
        raise RuntimeError("couldn't read the phone's stay-awake setting")
    return setting


def restore_awake(setting):
    key = "global stay_on_while_plugged_in"
    adb("shell", f"settings delete {key}" if setting == "null" else f"settings put {key} {int(setting)}")


# Sends one message and waits for its answer; None after timeout seconds.
def ask(message, new_chat, timeout):
    check_awake()
    before = len(answers())
    adb("shell", f"am start -n {APP}/.MainActivity --es send {shlex.quote(message)} --ez new_chat {str(new_chat).lower()}")
    end = time.time() + timeout
    while time.time() < end:
        time.sleep(2)
        lines = answers()
        if len(lines) > before:
            return json.loads(lines[before])
    return None


CALL = r"<function=([^>]+)>|call:(\w+)\{|<\|tool_call_start\|>\[(\w+)\(|\[TOOL_CALLS\](\w+)\[ARGS\]"


# Lower case, with typographic apostrophes and spaces as plain ones, so "I’m" matches "I'm".
def plain(text):
    return re.sub("[   ]", " ", text.replace("’", "'")).lower()


# Whether the word is in the text. A number mustn't continue into more digits: "20" isn't in "2026".
def found(word, text):
    word = plain(word)
    return re.search((r"(?<!\d)" if word[:1].isdigit() else "") + re.escape(word) +
                     (r"(?!\d)" if word[-1:].isdigit() else ""), text) is not None


# Whether a recorded call did its job: an action worked, or opened its app (as if). A read only had to run: "can't read this
# file" is a result too. A refused action counts if the case refuses on purpose. Skipped calls never count.
def worked(call, case):
    good = ["success", "opened_app"] + ["refused"] * bool(case.get("refuse")) + ["error"] * (not call["action"])
    return call["outcome"] in good


# What failed in an answer: tools that had to work and didn't, tools the model wrote a call for and mustn't (Qwen's
# <function=NAME>, Gemma's call:NAME{, LFM's <|tool_call_start|>[NAME(, Ministral's [TOOL_CALLS]NAME[ARGS]), words in the calls ("call_has"), in the tool results ("result_has": the dates and times
# Hven resolved) and in the reply, an empty or too short reply.
# "has" entries may list alternatives: "412.50|412,50". "not_only": the reply mustn't be just that word.
def check(case, answer):
    if answer is None:
        return ["no answer before the timeout"]
    called = ["".join(name) for out in answer["outputs"] for name in re.findall(CALL, out)]
    calls = plain(" ".join(out[re.search(CALL, out).start():] for out in answer["outputs"] if re.search(CALL, out)))
    # The reply without a thinking model's reasoning (<think>...</think>).
    reply = plain(answer["outputs"][-1].split("</think>")[-1]).strip() if answer["outputs"] else ""
    # After a refusal, opening another app or something the phone can't do, the model doesn't speak: the user reads the tool's result.
    if answer.get("stop_reason") in ("refused", "opened_app", "unknown_outcome", "not_possible"):
        reply = plain(answer["results"][-1])
    done = [c for c in answer["tool_calls"] if worked(c, case)]
    fails = [f"{t} didn't run" if t in called else f"didn't call {t}"
             for t in case.get("calls", []) if t not in [c["name"] for c in done]]
    fails += [f"called {t}" for t in case.get("no_calls", []) if t in called]
    fails += [f"the calls lack {w}" for w in case.get("call_has", []) if not found(w, calls)]
    fails += [f"the results lack {w}" for w in case.get("result_has", []) if not found(w, plain(" ".join(c["result"] for c in done)))]
    fails += [f"reply lacks {w}" for w in case.get("has", []) if not any(found(a, reply) for a in w.split("|"))]
    fails += [f"reply has {w}" for w in case.get("lacks", []) if found(w, reply)]
    if case.get("not_only") and re.sub(r"\W", "", reply) == re.sub(r"\W", "", case["not_only"].lower()):
        fails.append(f"reply is only {case['not_only']}")
    if case.get("result", "done") == "done" and not reply:
        fails.append("empty reply")
    if len(reply) < case.get("min_chars", 0):
        fails.append(f"reply shorter than {case['min_chars']} characters")
    return fails


# One case as markdown: verdict, timing, every model output and tool result in order.
def report(case, answer, fails):
    lines = [f"## {'PASS' if not fails else 'FAIL'} {case['name']}", "", f"**Message:** {case['message']}"]
    if case.get("note"):
        lines.append(f"**Expected:** {case['note']}")
    if fails:
        lines.append(f"**Failed:** {'; '.join(fails)}")
    if answer:
        lines.append(f"**Time:** {answer['seconds']:.1f} s (first word {answer['first_word']:.1f} s)")
        lines.append("")
        for i, out in enumerate(answer["outputs"]):
            lines += ["```", out.strip(), "```"]
            if i < len(answer["results"]):
                lines += ["→ result:", "```", answer["results"][i].strip(), "```"]
    return "\n".join(lines) + "\n"
