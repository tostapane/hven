#!/usr/bin/env python3
# Turns a run's report.md into one HTML file that opens offline in any browser, with no scripts or links outside it.
#   report_html.py evaluation/results/RUN/report.md      writes report.html next to it
import html
import sys
from pathlib import Path

import markdown

STYLE = """body{font:15px/1.5 system-ui,sans-serif;max-width:72rem;margin:2rem auto;padding:0 1rem;color:#1d1d1f}
table{border-collapse:collapse;margin:.5rem 0 1rem}td,th{border:1px solid #ccc;padding:.2rem .5rem;vertical-align:top;text-align:left}
pre{background:#f4f4f4;padding:.5rem;overflow-x:auto;white-space:pre-wrap}details{margin:.5rem 0 1.5rem}summary{cursor:pointer}"""


# The page for a report. The full traces in <details> are Markdown too, so they get md_in_html's markdown="1". Tags inside
# a line, like a model's <think>, stay text: only the report's own <details> lines are HTML.
def page(text, title):
    text = text.replace("<details><summary>", '<details markdown="1"><summary>')
    converter = markdown.Markdown(extensions=["tables", "fenced_code", "md_in_html"])
    converter.inlinePatterns.deregister("html")
    body = converter.convert(text)
    return f'<!DOCTYPE html>\n<html><head><meta charset="utf-8"><title>{html.escape(title)}</title><style>{STYLE}</style></head>\n<body>\n{body}\n</body></html>\n'


if __name__ == "__main__":
    source = Path(sys.argv[1])
    target = source.with_suffix(".html")
    target.write_text(page(source.read_text(), source.parent.name))
    print(target)
