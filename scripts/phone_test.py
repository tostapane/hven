#!/usr/bin/env python3
# Sends test messages to Hven on the phone (debug build, adb connected), checks each answer and writes
# a report. Usage: python3 scripts/phone_test.py scripts/files.jsonl [--only NAME_PREFIX]
# Report: build/phone-tests/<time>.md. Standard library only.
import argparse
import json
import os
import re
import shlex
import statistics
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


# Sends one message and waits for its answer; None after timeout seconds.
# With the screen off or locked Android freezes or slows Hven, so either stops the run.
def ask(message, new_chat, timeout):
    if "mWakefulness=Awake" not in adb("shell", "dumpsys power"):
        raise RuntimeError("the phone's screen is off: plug it in (stay awake) or set a long screen timeout")
    if "isKeyguardShowing=true" in adb("shell", "dumpsys window"):
        raise RuntimeError("the phone is locked: unlock it (behind the lock screen Hven only gets the slow cores)")
    before = len(answers())
    adb("shell", f"am start -n {APP}/.MainActivity --es send {shlex.quote(message)} --ez new_chat {str(new_chat).lower()}")
    end = time.time() + timeout
    while time.time() < end:
        time.sleep(2)
        lines = answers()
        if len(lines) > before:
            return json.loads(lines[before])
    return None


# What failed in an answer: tools called or not (Qwen's <function=NAME>, Gemma's call:NAME{, LFM's
# <|tool_call_start|>[NAME(), words in the reply.
# "has" entries may list alternatives: "412.50|412,50". "not_only": the reply mustn't be just that word.
def check(case, answer):
    if answer is None:
        return ["no answer before the timeout"]
    called = [a or b or c for out in answer["outputs"]
              for a, b, c in re.findall(r"<function=([^>]+)>|call:(\w+)\{|<\|tool_call_start\|>\[(\w+)\(", out)]
    # The reply without a thinking model's reasoning (<think>...</think>).
    reply = answer["outputs"][-1].split("</think>")[-1].lower() if answer["outputs"] else ""
    fails = [f"didn't call {t}" for t in case.get("calls", []) if t not in called]
    fails += [f"called {t}" for t in case.get("no_calls", []) if t in called]
    fails += [f"reply lacks {w}" for w in case.get("has", []) if not any(a.lower() in reply for a in w.split("|"))]
    fails += [f"reply has {w}" for w in case.get("lacks", []) if w.lower() in reply]
    if case.get("not_only") and re.sub(r"\W", "", reply) == re.sub(r"\W", "", case["not_only"].lower()):
        fails.append(f"reply is only {case['not_only']}")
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


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("cases")
    parser.add_argument("--only", default="", help="run only cases whose name starts with this")
    parser.add_argument("--timeout", type=int, default=240, help="seconds to wait for one answer")
    args = parser.parse_args()
    cases = [json.loads(l) for l in open(args.cases) if l.strip() and not l.startswith("#")]
    cases = [c for c in cases if c["name"].startswith(args.only)]

    adb("shell", "input keyevent KEYCODE_WAKEUP")
    adb("shell", "svc power stayon true")
    adb("logcat", "-c")
    out = Path("build/phone-tests") / time.strftime("%Y%m%d-%H%M%S.md")
    out.parent.mkdir(parents=True, exist_ok=True)
    parts, passed, answered = [], 0, []
    try:
        for case in cases:
            answer = ask(case["message"], case.get("new_chat", True), args.timeout)
            fails = check(case, answer)
            passed += not fails
            print(f"{'PASS' if not fails else 'FAIL'} {case['name']}" + (f": {'; '.join(fails)}" if fails else ""), flush=True)
            parts.append(report(case, answer, fails))
            answered += [answer] if answer else []
            write(out, args.cases, passed, len(parts), parts, answered)
        adb("shell", "svc power stayon false")
    except subprocess.CalledProcessError as e:
        print(f"Stopped: adb failed ({' '.join(e.cmd[1:])}). Is the phone connected? adb devices", flush=True)
    except RuntimeError as e:
        print(f"Stopped: {e}", flush=True)
    if answered:
        print("median first word %.1f s, whole answer %.1f s" % (
            statistics.median(a["first_word"] for a in answered), statistics.median(a["seconds"] for a in answered)))
    print(f"{passed}/{len(parts)} passed, report: {out}")


# Writes the report so far: medians of first word and whole answer, search and warm-up times from the log.
def write(out, cases_file, passed, done, parts, answered):
    log = adb("logcat", "-d", "-s", "hven").splitlines()
    scans = [l.split("hven", 1)[-1].lstrip(" :") for l in log if "find_files:" in l or "warm-up" in l]
    header = f"# Phone test {time.strftime('%Y-%m-%d %H:%M')}: {passed}/{done} passed ({cases_file})\n\n"
    if answered:
        first = statistics.median(a["first_word"] for a in answered)
        whole = statistics.median(a["seconds"] for a in answered)
        header += f"Median first word {first:.1f} s, whole answer {whole:.1f} s ({len(answered)} answers)\n\n"
    if scans:
        header += "From the log:\n\n" + "".join(f"- {s}\n" for s in scans) + "\n"
    out.write_text(header + "\n".join(parts))


if __name__ == "__main__":
    main()
