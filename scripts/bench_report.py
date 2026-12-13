# Produces per-attempt and paired overnight reports from the saved JSON.
# Values are derived from the unrounded device counters. Missing measurements stay blank.
import json
import statistics
from pathlib import Path

from bench_cases import TOOLS

MIB = 1024 * 1024


# Divides two measured values, preserving unavailable and undefined rates.
def ratio(a, b):
    return a / b if a is not None and b else None


# Subtracts two measured counters, leaving unsupported counters blank.
def delta(end, start):
    return end - start if end is not None and start is not None else None


# Makes Markdown table cells safe for model text, names and error messages.
def cell(value):
    return str(value).replace("|", "&#124;").replace("\n", " ")


# Displays median, observed range and number of samples.
def distribution(values):
    if not values:
        return "—"
    mid = statistics.median(values)
    if len(values) == 1:
        return f"{mid:.2f} (1)"
    return f"{mid:.2f} [{min(values):.2f}, {max(values):.2f}] ({len(values)})"


# Metrics for either an after-case memory snapshot or an app setup snapshot.
def memory(snapshot):
    keys = {"rss_bytes": "RSS", "rss_anon_bytes": "anonymous RSS", "rss_file_bytes": "file-backed RSS",
            "peak_rss_bytes": "peak RSS", "swap_bytes": "swap", "mem_available_bytes": "available device RAM",
            "resident_bytes": "cached GGUF", "gguf_bytes": "GGUF size"}
    values = {f"{label} MiB": ratio(snapshot.get(k), MIB) for k, label in keys.items()}
    fraction = ratio(snapshot.get("resident_bytes"), snapshot.get("gguf_bytes"))
    values["cached GGUF %"] = fraction * 100 if fraction is not None else None
    return values


# Metrics for one repeat's setup or for one finished case.
def metrics(record, name):
    setup = record.get("setup", {})
    if name == "Setup":
        prefix = setup.get("prefix", {})
        result = {"load s": setup.get("load_s"), "prefix warm-up s": setup.get("warm_up_s"),
                  "cached prefix tokens": setup.get("system_tokens"),
                  "prefix check ms": prefix.get("check_ms"), "prefix start restore ms": prefix.get("restore_ms"),
                  "prefix read ms": prefix.get("read_ms"), "prefix write ms": prefix.get("write_ms"),
                  "prefix copy MiB": ratio(prefix.get("bytes"), MIB),
                  "load reads MiB": ratio(setup.get("load_read_bytes"), MIB),
                  "repacked weights MiB": ratio(setup.get("repacked_weight_bytes"), MIB),
                  "file-mapped experts MiB": ratio(setup.get("mapped_expert_bytes"), MIB),
                  "warm-up reads MiB": ratio(setup.get("warmup_read_bytes"), MIB)}
        for field, label in (("before_load", "before load"), ("after_warmup", "after warm-up")):
            result.update({f"{label} {k}": v for k, v in memory(setup.get(field, {})).items()})
        for sensor in ("ap", "skin", "bat", "status"):
            seen = [t[sensor] for t in [record.get("start_temps", {}), *record.get("temps", [])] if sensor in t]
            result[f"starting {sensor}"] = record.get("start_temps", {}).get(sensor)
            result[f"peak {sensor}"] = max(seen, default=None)
        return result
    row = next((c for c in record["cases"] if c["name"] == name), None)
    if not row or not row["passed"]:
        return {}
    a = row["answer"]
    result = {"first output s": a.get("first_word"), "complete s": a.get("seconds"),
              "prefix restore ms": a.get("restore_ms"), "reads MiB": ratio(a.get("storage_read_bytes"), MIB),
              "prompt tokens": a.get("prompt_tokens"), "prefill ms": a.get("prompt_ms"),
              "output/decode counter": a.get("answer_tokens"), "generation ms": a.get("answer_ms"),
              **memory(a.get("snapshot", {}))}
    for key, label in (("context_used", "context used tokens"), ("context_peak", "context peak tokens"), ("rebuilds", "context rebuilds")):
        result[label] = a.get(key)
    if a.get("rebuild"):
        result |= {"rebuild ms": a["rebuild"]["ms"], "rebuild kept tokens": a["rebuild"]["kept_tokens"]}
    if a.get("tool_calls"):
        result["tool attempts"] = len(a["tool_calls"])
        result["tool execution s"] = sum(s["tool_s"] for s in a["steps"] if "tool_s" in s)
    if row.get("idle_before"):
        before, after = row["idle_before"], row["idle_after"]
        idle_reads = delta(after.get("storage_read_bytes"), before.get("storage_read_bytes"))
        total = delta(a["snapshot"].get("storage_read_bytes"), before.get("storage_read_bytes"))
        result["idle reads MiB"] = ratio(idle_reads, MIB)
        result["idle + reply reads MiB"] = ratio(total, MIB)
        for key in ("rss_bytes", "swap_bytes", "resident_bytes"):
            result[f"idle change {key[:-6]} MiB"] = ratio(delta(after.get(key), before.get(key)), MIB)
    p = a.get("probe")
    if p:
        result.update({"prompt tokens": p["prompt_tokens"], "prefill ms": p["prefill_ms"],
                       "output/decode counter": p["output_tokens"], "generation ms": p["decode_ms"]})
        for phase in ("prefill", "decode"):
            result[f"{phase} reads MiB"] = ratio(p.get(f"{phase}_read_bytes"), MIB)
            phase_ms = p.get(f"{phase}_ms")
            phase_ns = phase_ms * 1e6 if phase_ms is not None else None
            result[f"{phase} average cores"] = ratio(p.get(f"{phase}_cpu_ns"), phase_ns)
        stamps = p["checkpoints_ms"]
        for lo, hi in ((1, 16), (16, 64), (64, 128), (128, 256)):
            if str(hi) in stamps:
                result[f"through token {hi} s"] = stamps[str(hi)] / 1000
                result[f"decode {lo + 1}–{hi} tok/s"] = ratio((hi - lo) * 1000, stamps[str(hi)] - stamps[str(lo)])
    result["prefill tok/s"] = ratio(result["prompt tokens"] * 1000, result["prefill ms"])
    count = p["output_tokens"] - 1 if p else a["answer_tokens"]
    result["decode tok/s"] = ratio(count * 1000, result["generation ms"])
    return result


# Saves a reader-friendly account of the run next to its JSON record.
def attempt_report(path, record):
    lines = [f"# {path.stem}", "", f"{record['name']} · round {record['round']} · seed {record['seed']} · {record['status']}",
             "", f"[Raw measurements and tool traces]({path.name})", ""]
    if record.get("error"):
        lines += [str(record["error"]), ""]
    setup = record.get("setup", {})
    if setup:
        lines += [f"{setup.get('phone')} · {setup.get('soc')} · {setup.get('model')} · {setup.get('backend')}", ""]
        limits = ("context", "attempts", "step_tokens", "message_tokens", "answer_tokens", "history_tokens", "failures")
        lines += ["Limits: " + ", ".join(f"{k} {setup.get(k)}" for k in limits), ""]
        prefix = setup.get("prefix", {})
        missed = record.get("prefix_miss")
        lines += [f"System prompt: {prefix.get('result', 'unknown')}" + (f" ({prefix['reason']})" if prefix.get("reason") else "")
                  + (f". The start before it missed ({missed.get('reason')}) and read the prompt in {missed.get('read_ms', 0) / 1000:.0f} s" if missed else ""), ""]
    lines += ["| Case | Verdict | Ended | Context used | Rebuilds | First output s | Complete s | Prefill tok/s | Decode tok/s | RSS MiB | Swap MiB | Reads MiB |",
              "|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|"]
    for row in record["cases"]:
        vals = metrics(record, row["name"])
        numbers = [vals.get(key) for key in ("first output s", "complete s", "prefill tok/s", "decode tok/s",
                                              "RSS MiB", "swap MiB", "reads MiB")]
        lines.append("| " + " | ".join([row["name"], cell(", ".join(row["fails"]) or "pass"),
                                       *(str(row["answer"].get(k, "—")) for k in ("stop_reason", "context_used", "rebuilds")),
                                       *(f"{v:.2f}" if v is not None else "—" for v in numbers)]) + " |")
    path.with_suffix(".md").write_text("\n".join(lines) + "\n")


# Writes paired comparisons using only complete attempts of the same round (one seed) with passing workloads.
def morning_report(path, state):
    plan = state["plan"]
    profiles = [p["name"] for p in plan["profiles"]]
    baseline = profiles[0]
    records = {name: {} for name in profiles}
    seeds = plan["seeds"]
    lines = ["# Benchmark comparison", "", f"Baseline **{baseline}** · {plan['suite']} · one round per seed: {seeds}",
             "", "| Profile | Round | Seed | Attempt | Status | Cases passed | Details |", "|---|---:|---:|---:|---|---|---|"]
    for filename in state["attempts"]:
        record_path = path.parent / filename
        r = json.loads(record_path.read_text())
        attempt_report(record_path, r)
        passed = sum(c["passed"] for c in r["cases"])
        detail = [r["error"]] if r.get("error") else []
        detail += [f"{c['name']} ({', '.join(c['fails'])})" for c in r["cases"] if not c["passed"]]
        if r.get("setup"):
            gap = set(r["setup"]["tools"]) - TOOLS
            if gap:
                detail.append(f"Tools lacking a case: {', '.join(sorted(gap))}")
        lines.append(f"| {r['name']} | {r['round']} | {r['seed']} | [{r['attempt']}]({record_path.stem}.md) | {r['status']} "
                     f"| {passed}/{len(r['cases'])} | {cell(' · '.join(detail))} |")
        if r["status"] == "complete":
            records[r["name"]][r["round"]] = r
    lines += ["", "Cases passed per seed (complete rounds). The spread over seeds is the noise of one pass.", "",
              "| Profile | " + " | ".join(f"Seed {s}" for s in seeds) + " | Lowest-highest |", "|---" + "|---:" * (len(seeds) + 1) + "|"]
    for name in profiles:
        counts = {i: sum(c["passed"] for c in r["cases"]) for i, r in records[name].items()}
        spread = f"{min(counts.values())}-{max(counts.values())}" if counts else "—"
        lines.append(f"| {name} | " + " | ".join(str(counts.get(i + 1, "—")) for i in range(len(seeds))) + f" | {spread} |")
    if state.get("estimate_s"):
        lines += ["", f"Estimated wall time per complete round from round one: {state['estimate_s']:.0f} s."]
    lines += ["", "Values show median [min, max] (samples). Differences use candidate minus baseline within the same round.",
              "Failed cases and partial attempts appear above. Only matched passing cases enter a paired difference."]
    names = ["Setup"] + list(dict.fromkeys(c["name"] for rounds in records.values()
                                         for r in rounds.values() for c in r["cases"]))
    for name in names:
        samples = {pr: {i: metrics(r, name) for i, r in rounds.items()} for pr, rounds in records.items()}
        fields = list(dict.fromkeys(k for rounds in samples.values() for m in rounds.values() for k in m))
        lines += ["", f"## {name}", "", "| Metric | " + " | ".join(profiles) + " |",
                  "|---" + "|---" * len(profiles) + "|"]
        for field in fields:
            values = {pr: {i: m[field] for i, m in rounds.items() if m.get(field) is not None}
                      for pr, rounds in samples.items()}
            cols = []
            for pr in profiles:
                v = values[pr]
                summary = distribution(list(v.values()))
                if pr != baseline and v:
                    paired = [v[i] - values[baseline][i] for i in sorted(v.keys() & values[baseline].keys())]
                    summary += f" · Δ {distribution(paired)}"
                cols.append(summary)
            lines.append("| " + field + " | " + " | ".join(cols) + " |")
    path.with_suffix(".md").write_text("\n".join(lines) + "\n")
