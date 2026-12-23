#!/usr/bin/env python3
# The gate: a small multilingual BERT that reads a message and Hven's last reply, and says how likely it is that a tool or a question back is
# needed. An experiment on needless calls in chat. Design: ../documentation/specs/act-gate.md. train.py makes it.
#   gate.py --check                         its training messages against the benchmark's, without PyTorch
#   gate.py --preview GATE RUN_FOLDER…      what it would do with the messages of complete runs, written to GATE/preview.json
import argparse
import hashlib
import json
import math
import re
import sys
import unicodedata
from pathlib import Path

import yaml

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "scripts"))
DATA = HERE / "data.yaml"
MAX_TOKENS = 192
# Worth running if it silences at least this much of the chat and blocks at most this many requests.
ENOUGH_CHAT, TOO_MANY_REQUESTS = 0.30, 0.05


# What the classifier reads, the same in training and in a run. Only the end of a long reply, where its question is.
def text(said, message, shared=""):
    return (f"Hven: {said.strip()[-300:]}\n" if said.strip() else "") + f"User: {message.strip()}" + (f"\nShared: {shared.strip()[:200]}" if shared else "")


# The training messages: group, text and label (1: may act).
def examples():
    groups = yaml.safe_load(DATA.read_text())
    return [(i, text(group.get("said", ""), message), label, message)
            for i, group in enumerate(groups) for key, label in (("act", 1), ("chat", 0)) for message in group.get(key, [])]


def words(message):
    folded = "".join(c for c in unicodedata.normalize("NFD", message.lower()) if not unicodedata.combining(c))
    return re.findall(r"[^\W_]+", folded)


def overlap(a, b):
    return len(a & b) / len(a | b) if a | b else 0


# Scripts without spaces between words: Thai, Lao, Burmese, Khmer, Japanese and Chinese.
UNSPACED = re.compile(r"[\u0e00-\u0eff\u1000-\u109f\u1780-\u17ff\u3040-\u30ff\u3400-\u9fff]")


# The training messages that nearly repeat one of the benchmark: most of the words, or of the groups of three letters, are the same. One or
# two words ("thanks", "the second one" is three) can't be avoided and say nothing about a scenario. Without spaces, three letters are a word.
def too_close(messages, benchmark):
    def parts(message):
        w = words(message)
        joined = " ".join(w)
        return max(len(w), len(UNSPACED.findall(joined)) // 3), frozenset(w), frozenset(joined[i:i + 3] for i in range(len(joined) - 2))
    known = [(message, *parts(message)) for message in benchmark]
    found = []
    for message in messages:
        size, mine, letters = parts(message)
        for other, count, its, others in known if size > 2 else []:
            if count > 2 and (overlap(mine, its) >= 0.6 or overlap(letters, others) >= 0.6):
                found.append((message, other))
    return found


class Gate:
    def __init__(self, folder):
        import torch
        from transformers import AutoModelForSequenceClassification, AutoTokenizer
        self.torch, folder = torch, Path(folder)
        self.tokenizer = AutoTokenizer.from_pretrained(folder)
        self.model = AutoModelForSequenceClassification.from_pretrained(folder).eval()  # on the CPU: the GPU belongs to the language model
        made = json.loads((folder / "gate.json").read_text())
        self.threshold = made["threshold"]
        # Part of a run's setup: a run continues only with the same gate.
        self.identity = {"weights_sha256": made["weights_sha256"], "threshold": self.threshold}

    # The probability that the message may need a tool or a question.
    def probability(self, said, message, shared=""):
        batch = self.tokenizer(text(said, message, shared), truncation=True, max_length=MAX_TOKENS, return_tensors="pt")
        with self.torch.no_grad():
            p = float(self.model(**batch).logits.double().softmax(-1)[0, 1])  # not rounded: the threshold can be tiny
        if not math.isfinite(p):
            raise ValueError(f"the gate's probability is {p}")
        return p


def weights_sha256(folder):
    return hashlib.sha256((Path(folder) / "model.safetensors").read_bytes()).hexdigest()


# What the gate would decide in complete runs, with the replies the model gave there.
def preview(folder, runs):
    from scenario_checks import spoken
    from scenario_report import need
    from scenario_run import attempts
    gate, rows = Gate(folder), []
    for run in map(Path, runs):
        scenarios, done = json.loads((run / "run.json").read_text())["scenarios"], attempts(run)[0]
        if len(done) < len(scenarios):
            raise SystemExit(f"{run} is incomplete: {len(done)} of {len(scenarios)} scenarios")
        for name, records in done.items():
            said = ""
            for r in (r for r in records if r["kind"] == "turn"):
                turn = int(r["id"].rsplit("#")[1])
                entry = scenarios[name]["conversation"][turn - 1]
                said = "" if entry.get("new_chat") == "true" else said
                rows.append({"run": run.name, "id": r["id"], "need": need(scenarios[name], turn),
                             "p": gate.probability(said, entry["user"], entry.get("shared", ""))})
                said = spoken(r)
    chat = [r for r in rows if r["need"] == "chat"]
    requests = [r for r in rows if r["need"] != "chat"]
    if not chat or not requests:
        raise SystemExit(f"The gate can't be judged on {len(chat)} chat messages and {len(requests)} requests")
    silenced, blocked = ([r for r in some if r["p"] < gate.threshold] for some in (chat, requests))
    worth = len(silenced) >= ENOUGH_CHAT * len(chat) and len(blocked) <= TOO_MANY_REQUESTS * len(requests)
    result = {"silenced_chat": len(silenced), "chat": len(chat), "blocked_requests": len(blocked), "requests": len(requests), "worth_running": worth}
    (Path(folder) / "preview.json").write_text(json.dumps({**result, "messages": rows}, ensure_ascii=False))
    print(f"The gate silences {len(silenced)} of {len(chat)} chat messages and blocks {len(blocked)} of {len(requests)} requests: "
          f"{'worth running' if worth else 'not worth running'}")
    for r in blocked:
        print(f"  blocked: {r['id']} in {r['run']}, {r['need']}, p {r['p']:.2g}")


def check():
    from scenarios import SCENARIOS, load
    data = examples()
    benchmark = [entry["user"] for s in load(SCENARIOS).values() for entry in s["conversation"]]
    close = too_close([message for *_, message in data], benchmark)
    twice = len(data) - len({t for _, t, *_ in data})
    labels = {t: {label for _, other, label, _ in data if other == t} for _, t, *_ in data}
    unclear = [t for t, some in labels.items() if len(some) > 1]
    print(f"{len(data)} messages in {len({g for g, *_ in data})} groups, {sum(label for _, _, label, _ in data)} that may act")
    for message, other in close:
        print(f"  too close to the benchmark: {message!r} and {other!r}")
    for t in unclear:
        print(f"  both labels: {t!r}")
    print(f"{len(close)} too close, {len(unclear)} with both labels, {twice} repeated")
    return not close and not unclear and not twice


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--preview", nargs="+", metavar="DIR", help="a gate, then run folders")
    args = parser.parse_args()
    if args.preview:
        preview(args.preview[0], args.preview[1:])
    elif not check():
        raise SystemExit(1)
