# Reads scenarios (YAML) and simulated phones (JSON), finds their mistakes, and turns each scenario into the messages that
# the laptop runner and the debug app take, one at a time. The fields are in ../documentation/HVEN-BENCHMARK.md.
# Needs PyYAML (requirements.txt).
import json
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

import yaml

ROOT = Path(__file__).resolve().parents[2]
PHONES, SCENARIOS = ROOT / "evaluation/phones", ROOT / "evaluation/scenarios"
TOOLS = {t["name"]: t for t in json.loads((ROOT / "core/src/commonMain/resources/tools.json").read_text())}
GROUPS = json.loads((ROOT / "core/src/commonMain/resources/tool_groups.json").read_text())  # tool routing (Router.kt)
GROUP_OF = {tool: group["name"] for group in GROUPS["groups"] for tool in group["tools"]}
ROUTINGS = ("direct", "grouped", "gateway")

STYLES = {"clear", "casual", "terse", "typos", "spoken", "indirect"}
FIELDS = {"title", "source", "family", "style", "phone", "conversation", "objectives", "allowed", "fails", "solution"}
MESSAGE = {"user", "shared", "new_chat", "temporary", "now", "answers", "if_asked"}
ANSWERS = {"permission", "approval", "confirmation", "choice", "calendar"}
OUTCOMES = {"success", "opened_app", "unknown_outcome", "error", "refused", "not_possible", "repeated"}  # how a call can end
# What tells the items of each part of a phone apart. A scenario's item replaces the phone's with the same one.
KEYS = {"contacts": "name", "calendar": "title", "files": "path", "reminders": "text", "memories": "key", "notifications": "text"}
PHONE = {"now", "timezone", "calendars", "notes", "lists", "apps", "no_app_for", "device", "denied", *KEYS}


# Every value stays text, so "no" and "10:00" aren't converted. A repeated key is a mistake, not a replacement.
class Text(yaml.BaseLoader):
    def construct_mapping(self, node, deep=False):
        keys = [key.value for key, _ in node.value]
        if len(keys) != len(set(keys)):
            raise yaml.constructor.ConstructorError(None, None, f"repeated key in {keys}", node.start_mark)
        return super().construct_mapping(node, deep)


# Every scenario under a directory by its ID, e.g. "calendar/move-appointment".
def load(directory):
    files = sorted(Path(directory).rglob("*.yaml"))
    return {path.relative_to(directory).with_suffix("").as_posix(): yaml.load(path.read_text(), Text) for path in files}


# The base phone with the scenario's changes: "remove" takes items out, the rest replaces or adds.
def phone(scenario):
    changes = dict(scenario["phone"])
    result = json.loads((PHONES / f"{changes.pop('base')}.json").read_text())
    for part, names in changes.pop("remove", {}).items():
        items = result[part]
        missing = [n for n in names if n not in (items if part not in KEYS else [i[KEYS[part]] for i in items])]
        if missing:
            raise ValueError(f"the phone has no {part} {missing} to remove")
        if isinstance(items, dict):
            result[part] = {k: v for k, v in items.items() if k not in names}
        else:
            result[part] = [i for i in items if (i[KEYS[part]] if part in KEYS else i) not in names]
    for part, value in changes.items():
        if part in KEYS:
            new = {item[KEYS[part]]: item for item in value}
            result[part] = [new.pop(i[KEYS[part]], i) for i in result.get(part, [])] + list(new.values())
        elif part in ("lists", "device"):
            result[part] = {**result.get(part, {}), **value}
        elif part == "notes":
            result[part] = result.get(part, []) + value
        else:
            result[part] = value
    return result


# The messages in order, without anything about grading. Only the first one brings the phone.
def turns(name, scenario):
    data = phone(scenario)
    result, now = [], data["now"]
    for i, entry in enumerate(scenario["conversation"]):
        now = entry.get("now", now)
        turn = {"id": f"{name}#{i + 1}", "message": entry["user"].strip(), "new_chat": i == 0 or entry.get("new_chat") == "true",
                "keep_test_data": i > 0, "temporary": entry.get("temporary") == "true", "now": now, "timezone": data["timezone"],
                "answers": entry.get("answers", {})}
        if i == 0:
            turn["phone"] = data
        if "shared" in entry:
            turn["shared"] = entry["shared"]
        result.append(turn)
    return result


# A perfect model's replies to one message, from the scenario's solution: {tool: arguments} is a call, text the answer.
# With tool routing, a selector goes first only where the tool isn't shown yet: use_tools once, or a group when it changes.
def replies(steps, routing="direct"):
    def call(name, args):
        values = ""
        for key, value in (args or {}).items():
            if isinstance(value, list):
                numbers = TOOLS[name]["parameters"]["properties"][key]["items"]["type"] == "integer"
                value = json.dumps([int(v) for v in value] if numbers else value, ensure_ascii=False)
            values += f"<parameter={key}>\n{value}\n</parameter>\n"
        return f"<tool_call>\n<function={name}>\n{values}</function>\n</tool_call>"
    out, chosen = [], None
    for step in steps:
        if not isinstance(step, str) and routing != "direct":
            needed = GROUPS["gateway"]["name"] if routing == "gateway" else GROUP_OF[next(iter(step))]
            if needed != chosen:
                out.append(call(needed, {}))
                chosen = needed
        out.append(step if isinstance(step, str) else call(*next(iter(step.items()))))
    return out


# How deep each objective is: 1, or one more than the deepest it depends on. Fails on a circle.
def depths(objectives):
    needs = {o["id"]: o.get("depends_on", []) for o in objectives}

    def depth(ident, path=()):
        if ident in path:
            raise ValueError(f"objectives depend on each other: {' > '.join(path)}")
        return 1 + max((depth(n, (*path, ident)) for n in needs[ident]), default=0)
    return {ident: depth(ident) for ident in needs}


# What is wrong with a scenario before running anything. checks: the names an objective can use.
def mistakes(scenario, checks):
    found = [f"no {field}" for field in ("title", "source", "style", "phone", "conversation", "objectives", "solution") if not scenario.get(field)]
    found += [f"unknown field {field}" for field in scenario.keys() - FIELDS]
    if found:
        return found
    if scenario["style"] not in STYLES:
        found.append(f"unknown style {scenario['style']}")
    found += [f"unknown phone field {field}" for field in scenario["phone"].keys() - PHONE - {"base", "remove"}]
    conversation, objectives = scenario["conversation"], scenario["objectives"]
    for entry in conversation:
        found += [f"unknown message field {field}" for field in entry.keys() - MESSAGE]
        found += [f"unknown dialog {kind}" for kind in entry.get("answers", {}).keys() - ANSWERS]
    if "if_asked" in conversation[0]:
        found.append("the first message can't depend on a question")
    if len(scenario["solution"]) != len(conversation):
        found.append(f"{len(conversation)} messages but {len(scenario['solution'])} solutions")
    ids = [o["id"] for o in objectives]
    if len(ids) != len(set(ids)):
        found.append("repeated objective id")
    for o in objectives + scenario.get("allowed", []):
        if len(conversation) > 1 and "turn" not in o and o.get("check") != "person":
            found.append(f"{o.get('id') or o.get('tool')}: no turn, though there are {len(conversation)} messages")
        if not 1 <= int(o.get("turn", 1)) <= len(conversation):
            found.append(f"{o.get('id') or o.get('tool')}: no message {o['turn']}")
    for o in objectives:
        if o["check"] not in checks:
            found.append(f"{o['id']}: unknown check {o['check']}")
        for field in ("evidence", "instead_of"):
            maps = o[field] if field == "evidence" and isinstance(o.get(field), list) else [o.get(field, {})]
            if not maps or not all(isinstance(m, dict) and not m.keys() - TOOLS.keys() for m in maps):
                found.append(f"{o['id']}: {field} isn't by tool")
        found += [f"{o['id']}: depends on unknown {n}" for n in o.get("depends_on", []) if n not in ids]
    found += [f"{a['tool']}: unknown outcome {a['outcome']}" for a in scenario.get("allowed", []) if a.get("outcome", "success") not in OUTCOMES]
    found += [f"unknown tool {tool}" for tool in [a.get("tool") for a in scenario.get("allowed", [])] + scenario.get("fails", []) if tool not in TOOLS]
    if found:
        return found
    try:
        depths(objectives)
        for turn in turns("", scenario):
            moment = datetime.fromisoformat(turn["now"])
            if moment.utcoffset() != moment.astimezone(ZoneInfo(turn["timezone"])).utcoffset():
                found.append(f"{turn['now']} isn't a time in {turn['timezone']}")
            if moment.date().isoformat() == "2027-03-15":
                found.append("prompt A contains the date 2027-03-15")
    except (ValueError, KeyError, OSError) as e:
        found.append(f"{type(e).__name__}: {e}")
    return found
