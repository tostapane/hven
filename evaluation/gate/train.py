#!/usr/bin/env python3
# Trains the gate (gate.py) from data.yaml, on a GPU in a few minutes. Needs PyTorch and transformers, which Kaggle has.
#   train.py OUT [--base DIR] [--cpu]      OUT gets the weights, the tokenizer and gate.json. --base: the downloaded mmBERT-small
# Five models first, each tested on a fifth of the groups that it hasn't seen. Their answers together choose the threshold. The final
# model then learns from everything.
import argparse
import hashlib
import json
import math
import random
from pathlib import Path

import torch
import transformers
from transformers import AutoModelForSequenceClassification, AutoTokenizer, get_linear_schedule_with_warmup

from gate import DATA, MAX_TOKENS, examples, weights_sha256

BASE, REVISION = "jhu-clsp/mmBERT-small", "abc32620dd4f6ab06f5fbe905dc25f310618e09f"  # MIT license
SEED, FOLDS, EPOCHS, BATCH, RATE = 42, 5, 6, 32, 5e-5
BLOCKED = 0.02  # the share of requests that the gate may block, on messages it hasn't seen


def batches(tokenizer, rows, device):
    for i in range(0, len(rows), BATCH):
        some = rows[i:i + BATCH]
        yield tokenizer([t for _, t, *_ in some], truncation=True, max_length=MAX_TOKENS, padding=True, return_tensors="pt").to(device), \
            torch.tensor([label for _, _, label, _ in some], device=device)


def train(tokenizer, base, revision, rows, device):
    torch.manual_seed(SEED)
    model = AutoModelForSequenceClassification.from_pretrained(base, revision=revision, num_labels=2).float().to(device).train()
    steps = EPOCHS * -(-len(rows) // BATCH)
    optimizer = torch.optim.AdamW(model.parameters(), lr=RATE, weight_decay=0.01)
    schedule = get_linear_schedule_with_warmup(optimizer, steps // 10, steps)
    order = random.Random(SEED)
    for _ in range(EPOCHS):
        for batch, labels in batches(tokenizer, order.sample(rows, len(rows)), device):
            torch.nn.functional.cross_entropy(model(**batch).logits.float(), labels).backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
            schedule.step()
            optimizer.zero_grad()
    return model.eval()


def probabilities(model, tokenizer, rows, device):
    with torch.no_grad():
        found = [float(p) for batch, _ in batches(tokenizer, rows, device) for p in model(**batch).logits.double().softmax(-1)[:, 1]]
    if not all(map(math.isfinite, found)):
        raise SystemExit("The training failed: some probabilities aren't numbers. Nothing was saved.")
    return found


# The chance that a request gets a higher probability than a chat message: 1 is perfect, 0.5 is guessing.
def auc(requests, chat):
    return sum((r > c) + (r == c) / 2 for r in requests for c in chat) / (len(requests) * len(chat))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("out", type=Path)
    parser.add_argument("--base", help="a folder with mmBERT-small, instead of downloading it")
    parser.add_argument("--cpu", action="store_true", help="train without a GPU, which is slow")
    args = parser.parse_args()
    print(f"torch {torch.__version__}, transformers {transformers.__version__}", flush=True)
    if not args.cpu and not torch.cuda.is_available():
        raise SystemExit("PyTorch finds no CUDA GPU, so the gate isn't trained. --cpu trains without one.")
    base, revision = (args.base, None) if args.base else (BASE, REVISION)
    device = "cpu" if args.cpu else "cuda"
    print("Training on", "the CPU" if args.cpu else torch.cuda.get_device_name(), flush=True)
    tokenizer, rows = AutoTokenizer.from_pretrained(base, revision=revision), examples()
    groups = sorted({g for g, *_ in rows})
    random.Random(SEED).shuffle(groups)
    unseen = []  # (label, probability) of every message, from the model that hasn't seen its group
    for fold in range(FOLDS):
        held = set(groups[fold::FOLDS])
        test = [r for r in rows if r[0] in held]
        model = train(tokenizer, base, revision, [r for r in rows if r[0] not in held], device)
        mine = list(zip([label for _, _, label, _ in test], probabilities(model, tokenizer, test, device)))
        unseen += mine
        print(f"fold {fold + 1}: AUC {auc([p for label, p in mine if label], [p for label, p in mine if not label]):.3f}", flush=True)
        del model
        torch.cuda.empty_cache()
    requests, chat = (sorted(p for label, p in unseen if label == wanted) for wanted in (1, 0))
    threshold = requests[int(BLOCKED * len(requests))]  # lower ones are blocked
    result = {"base": BASE, "revision": REVISION, "data_sha256": hashlib.sha256(DATA.read_bytes()).hexdigest(), "threshold": threshold,
              "auc": round(auc(requests, chat), 4), "blocked_requests": sum(p < threshold for p in requests), "requests": len(requests),
              "silenced_chat": sum(p < threshold for p in chat), "chat": len(chat)}
    print("The requests it is least sure of:", " ".join(f"{p:.2g}" for p in requests[:30]), f"threshold {threshold:.3g}")
    model = train(tokenizer, base, revision, rows, device)
    probabilities(model, tokenizer, rows, device)
    if device == "cuda":
        print(f"At most {torch.cuda.max_memory_allocated() / 2**30:.1f} GiB of GPU memory")
    args.out.mkdir(parents=True, exist_ok=True)
    model.cpu().save_pretrained(args.out)
    tokenizer.save_pretrained(args.out)
    result["weights_sha256"] = weights_sha256(args.out)
    (args.out / "gate.json").write_text(json.dumps(result, indent=1))
    print(json.dumps(result, indent=1))


if __name__ == "__main__":
    main()
