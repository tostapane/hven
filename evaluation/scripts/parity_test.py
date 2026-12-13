#!/usr/bin/env python3
# Runs the same scripted chats (ScriptedChats.kt) on this computer and on the phone, and compares them line by line: calls,
# dialogs, results, stop reasons and what is saved. Also compares the simulated storage with the phone's SQLite.
# Needs the debug app and ./gradlew :evaluation:installDist. Run: python3 evaluation/scripts/parity_test.py (add --laptop for no phone)
import argparse
import difflib
import subprocess
import time

from laptop_test import BUILD
from phone import ADB, APP

FILES = f"/sdcard/Android/data/{APP}/files"


# The laptop's lines. Another time zone than the scripts' must not matter.
def laptop(zone):
    command = ["java", f"-Duser.timezone={zone}", "-cp", f"{BUILD}/install/evaluation/lib/*", "io.github.tostapane.hven.ParityKt"]
    return subprocess.run(command, stdout=subprocess.PIPE, encoding="utf-8", check=True).stdout.split("\n")


def shell(command):
    return subprocess.run([ADB, "shell", command], capture_output=True, encoding="utf-8", check=True).stdout


# The phone's lines, with the simulated storage and with SQLite.
def phone():
    names = [f"{FILES}/parity-simulated.txt", f"{FILES}/parity-sqlite.txt"]
    shell(f"rm -f {' '.join(names)}; am broadcast -n {APP}/.ParityCheck")
    until = time.time() + 60
    while time.time() < until:
        if shell(f"ls {names[1]} 2>/dev/null || true").strip():
            time.sleep(1)  # the file is being written
            return [shell(f"cat {name}").split("\n") for name in names]
        time.sleep(1)
    raise SystemExit("The phone wrote no result: is the debug app installed?")


def compare(name, expected, lines):
    changed = [line for line in difflib.unified_diff(expected, lines, lineterm="", n=0) if line[:3] not in ("---", "+++") and line[0] != "@"]
    print(f"{'FAIL' if changed else 'PASS'} {name}: {len(lines) - 1} lines" + "".join(f"\n  {line}" for line in changed))
    return not changed


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--laptop", action="store_true", help="without a phone: only print the laptop's lines")
    if parser.parse_args().laptop:
        return print("\n".join(laptop("Europe/Rome")), end="")
    expected = laptop("Europe/Rome")
    simulated, sqlite = phone()
    good = [compare("laptop in another time zone", expected, laptop("America/New_York")),
            compare("phone", expected, simulated), compare("phone with SQLite", expected, sqlite)]
    raise SystemExit(not all(good))


if __name__ == "__main__":
    main()
