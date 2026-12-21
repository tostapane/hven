# Generate Hven's four tool-call grammars from core/src/commonMain/resources/tools.json and tool_groups.json.
# Run python3 scripts/grammar.py after editing tools, or pass --check to detect drift. The rule "calls" lists the tools;
# tool routing (Router.kt) rewrites only that line to allow the selectors and the tools shown.

import argparse
import json
from pathlib import Path

RESOURCES = Path(__file__).resolve().parents[1] / "core/src/commonMain/resources"
ROOTS = {
    "qwen35": ('"<tool_call>\\n<function="', '"</function>\\n</tool_call>"'),
    "gemma4": ('<|tool_call> "call:"', '"}" <tool_call|>'),
    "lfm25": ('<|tool_call_start|> "["', '")]" <|tool_call_end|>'),
    "ministral3": ("<[9]>", '"}"'),
}
# Ministral's markers by token id, the only way a grammar can name them: [TOOL_CALLS] is 9 and [ARGS] 32 in both GGUFs
# (Q4_K_M and Q3_K_S, read 2026-12-20). inference/grammar_test.cpp turns them back into text.
ARGS = "<[32]>"
# A JSON string's characters: escapes allowed, control characters and the start of a marker ("<", "[") not.
JSON_CHAR = r'([^"\\<\[\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4}))'
SHAPES = {
    "integer": "[0-9]{1,4}", "id": "[0-9]{1,9}",
    "number": r'"-"? [0-9]{1,9} ("." [0-9]{1,6})?',
    "boolean": '("true" | "false")',
}
# Dates and times as TimeWords.kt reads them. Each is a rule of its own, shared by every tool.
NUMBER = "[0-9]{1,4}"
TIMES = {
    "weekday": '"monday" | "tuesday" | "wednesday" | "thursday" | "friday" | "saturday" | "sunday"',
    "date": '"today" | "tomorrow" | "yesterday" | (("this" | "next") " ")? weekday'
            f' | [+-] ({NUMBER} "d" | {NUMBER} "w" (" "? {NUMBER} "d")? | {NUMBER} "mo")'
            ' | ([0-9]{4} "-")? [0-9]{2} "-" [0-9]{2}',
    "period": 'date | ("this" | "next") " " ("week" | "weekend" | "month")',
    "time": '([01]? [0-9] | "2" [0-3]) ":" [0-5] [0-9] | ("1" [0-2] | "0"? [1-9]) (":" [0-5] [0-9])? " "? [aApP] "."? [mM] "."?',
    "unit": '"d" | " "? ("day" | "week" | "month") "s"?',
    "hours": f'{NUMBER} ("h" | " "? "hour" "s"?) | "an hour"',
    "minutes": f'{NUMBER} ("m" | " "? "min" ("ute")? "s"?)',
    "seconds": f'{NUMBER} ("s" | " "? "sec" ("ond")? "s"?)',
    "delay": '"in " (hours ((" and " | " "?) minutes)? | minutes ((" and " | " "?) seconds)? | seconds)',
    "day": f'date | "in " {NUMBER} unit',
    "clock": 'time | "all day"',
    "when": 'delay | day ((" at")? " " clock)? | clock (" " day)?',
    "duration": f'{NUMBER} "h" (" "? {NUMBER} "m")? (" "? {NUMBER} "s")? | {NUMBER} "m" (" "? {NUMBER} "s")? | {NUMBER} "s"',
    "shift": f'[+-] ({NUMBER} "mo" | {NUMBER} "w" (" "? {NUMBER} "d")? | {NUMBER} "d" (" "? {NUMBER} "h")? (" "? {NUMBER} "m")?'
             f' | {NUMBER} "h" (" "? {NUMBER} "m")? | {NUMBER} "m")',
}


# String delimiters depend on the model. Qwen arrays use JSON even though scalar strings are bare.
# Integers in arrays are ids, which keep growing. empty: the list or text may be empty. A list of choices can also be
# one choice without brackets.
def value(model, schema, shape=None, item=False, empty=False):
    kind = schema["type"]
    if kind == "array":
        element = value(model, schema["items"], item=True)
        elements = f'{element} ("," " "? {element})*'
        listed = f'"[" ({elements})? "]"' if empty else f'"[" {elements} "]"'
        return f'({listed} | {value(model, schema["items"])})' if "enum" in schema["items"] else listed
    if kind != "string":
        return SHAPES["id" if item and kind == "integer" else shape or kind]
    length = ("{0," if empty else "{1,") + str(schema.get("maxLength", 100)) + "}"
    content = shape if shape in TIMES else None
    if "enum" in schema:
        content = "(" + " | ".join(map(json.dumps, schema["enum"])) + ")"
    if model == "qwen35" and not item:
        return content or r'[^<\n]' + length
    if model == "ministral3":
        return r'"\"" ' + (content or JSON_CHAR + length) + r' "\""'
    if model == "gemma4":
        return 'q ' + (content or r'[^<\n]' + length) + ' q'
    choices = []
    for char in ('"', "'") if model == "lfm25" else ('"',):
        quote = json.dumps(char)
        text = content or '[^' + quote[1:-1] + r'\\<\n]' + length
        if char == "'" and not content:
            text = apostrophes(length)
        choices.append(f"{quote} {text} {quote}")
    return "(" + " | ".join(choices) + ")"


# LFM's template writes 'I'll call you' without escaping. Inside single quotes an apostrophe is text unless "," ")" or
# "]" follows, which only a closing quote can have. One more apostrophe can end the text: 'the Joneses''.
def apostrophes(length):
    return r'''(([^'\\<\n] | "'" [^'\\<\n,)\]])''' + length + r''' "'"? | "'")'''


# Each possible first argument gets one alternative. Later arguments carry their own separators.
# one_of: at least one of these must be there. An alternative that starts with another argument goes on until one is.
def arguments(names, required, separator, one_of):
    alternatives = []
    for i, first in enumerate(names):
        later = names[i + 1:]
        parts = [first]
        if one_of and first not in one_of:
            if not one_of.intersection(later):
                continue
            parts.append(separator + arguments(later, required, separator, one_of))
        else:
            for name in later:
                part = f"{separator}{name}"
                parts.append(part if name in required else f"({part})?")
        alternatives.append(" ".join(parts))
        if first in required:
            break
    if not names:
        return ""
    group = "(" + " | ".join(alternatives) + ")"
    return group if required or one_of else group + "?"


# The selectors of tool routing as zero-argument tools, after checking that every tool is in exactly one group and that
# no name is used twice. Router.kt makes the same.
def selectors(groups, tools):
    names = [tool["name"] for tool in tools]
    grouped = [name for group in groups["groups"] for name in group["tools"]]
    chosen = [groups["gateway"]] + groups["groups"]
    if sorted(grouped) != sorted(names) or len({c["name"] for c in chosen} | set(names)) != len(chosen) + len(names):
        raise ValueError("every tool must be in exactly one group, and a selector can't share a name")
    return [{"name": c["name"], "description": c["description"], "parameters": {"type": "object", "properties": {}, "required": []},
             "hven": {"kind": "read"}} for c in chosen]


# Emit one function and one rule per parameter in the model's declaration order. Only tools, not extra, go in "calls".
def build(model, tools, extra=()):
    before, after = ROOTS[model]
    rules = []
    functions = []
    for tool in [*tools, *extra]:
        name = tool["name"]
        rule = name.replace("_", "-")
        params = tool["parameters"]
        props = params["properties"]
        keys = sorted(props) if model == "gemma4" else list(props)
        options = tool["hven"]
        if rule in functions or rule in TIMES or not set(params["required"]) <= props.keys():
            raise ValueError(f"duplicate tool or unknown required argument in {name}")
        functions.append(rule)
        refs = {key: rule + "-" + key.replace("_", "-") for key in keys}
        for key, ref in refs.items():
            val = value(model, props[key], options.get("formats", {}).get(key), empty=key in options.get("allowEmpty", []))
            if model == "qwen35":
                body = f'"<parameter={key}>\\n" {val} "\\n</parameter>\\n"'
            elif model == "ministral3":
                body = json.dumps(f'"{key}":') + ' " "? ' + val
            else:
                body = json.dumps(key + (":" if model == "gemma4" else "=")) + " " + val
            rules.append(f"{ref} ::= {body}")
        suffix, sep = {"qwen35": (">\n", ""), "gemma4": ("{", '"," '), "lfm25": ("(", '", " '), "ministral3": ("", '"," " "? ')}[model]
        args = arguments(list(refs.values()), {refs[k] for k in params["required"]}, sep, {refs[k] for k in options.get("requireOne", [])})
        head = f'{json.dumps(name)} {ARGS} "{{"' if model == "ministral3" else json.dumps(name + suffix)
        rules.append(f"{rule} ::= {head} {args}".rstrip())
    if model == "gemma4":
        rules.append('q ::= <|"|>')
    rules += [f"{name} ::= {rule}" for name, rule in TIMES.items()]
    root = f"root ::= {before} calls {after}"
    calls = "calls ::= " + " | ".join(functions[:len(tools)])
    return "\n".join(["# Generated by scripts/grammar.py from tools.json and tool_groups.json.", root, calls, *rules, ""])


# Check mode leaves the committed files untouched.
if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    tools = json.loads((RESOURCES / "tools.json").read_text())
    extra = selectors(json.loads((RESOURCES / "tool_groups.json").read_text()), tools)
    for model in ROOTS:
        path = RESOURCES / (model + ".gbnf")
        grammar = build(model, tools, extra)
        if not args.check:
            path.write_text(grammar)
        elif not path.exists() or path.read_text() != grammar:
            raise SystemExit(f"Regenerate {path.name} with python3 scripts/grammar.py")
