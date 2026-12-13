#!/usr/bin/env python3
# Quality test: 10 cases (bench/quality.jsonl, ~10 min): tool calls, math, knowledge and traps where no tool should
# be called. Pass/fail per case, plus the same speed numbers as speed_test.py, which runs it.
# Run: python3 evaluation/scripts/quality_test.py [--model lfm] [--label TEXT] (same options as speed_test.py)
from speed_test import main

if __name__ == "__main__":
    main("bench/quality.jsonl")
