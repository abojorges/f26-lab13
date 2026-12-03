"""List, in order, what a Claude Code session ran, read, and changed.

Reads one session record (a .jsonl file under ~/.claude/projects/<project>/)
and prints one numbered line per event:

    USER   a prompt the person typed
    READ   a file the agent read with its Read tool
    EDIT   a file it changed with Edit (lines removed/added)
    WRITE  a file it created or overwrote with Write
    RAN    a shell command (Bash), with the key result lines it printed
    SAY    the start of a text reply
    TOOL   any other tool call

The app's task-list calls (mcp__ccd_turn__*) are bookkeeping, not actions; they
are left out unless --all is given. After the list it names the last edit (and
the last edit under src/) and every build, test, scan or curl command after it.

Paths are shortened so the output can go in a public repo: the repo root is
dropped, the home directory becomes ~, temp folders become <scratch>/<tasks>.

Usage:
    python3 -I tools/session_actions.py SESSION.jsonl [--turn TEXT] [--all] [--last-say]

    --turn TEXT   only the turn whose prompt starts with TEXT (up to the next prompt)
    --all         include the task-list bookkeeping calls
    --last-say    also print the full text of the last reply in the range
"""

import argparse
import json
import os
import re
import sys

CHECK = re.compile(r"\b(mvn|curl|pytest|gradle|npm test)\b")
RESULT_LINES = [
    re.compile(r"Tests run: \d+, Failures: \d+, Errors: \d+, Skipped: \d+$"),
    re.compile(r"BUILD (SUCCESS|FAILURE)"),
    re.compile(r"^HTTP/1\.1 \d{3}.*"),
    re.compile(r"Total bugs: \d+"),
    re.compile(r"^\d{3}( \d+ bytes)?$"),
]


def shorten(text, repo):
    home = os.path.expanduser("~")
    text = re.sub(r'cd "?' + re.escape(repo) + r'"? && ', "", text)
    text = text.replace(repo + "/", "").replace(repo, ".")
    text = re.sub(r"/private/tmp/claude-\d+/s/\d+/scratchpad", "<scratch>", text)
    text = re.sub(r"/private/tmp/claude-\d+/[^\s/]+/[0-9a-f-]+/tasks", "<tasks>", text)
    return text.replace(home, "~")


def one_line(text, width):
    text = " ".join(text.split())
    return text if len(text) <= width else text[: width - 3] + "..."


SCAN_FINDING = re.compile(r"(?:High|Medium|Low): .*?At (\w+\.java):\[line (\d+)\].* ([A-Z][A-Z_]+)$")


def result_summary(output):
    found = []
    for line in output.splitlines():
        line = re.sub(r"^\[(INFO|ERROR)\] ", "", line.strip())
        scan = SCAN_FINDING.search(line)
        if scan:
            found.append(f"{scan.group(3)} {scan.group(1)}:{scan.group(2)}")
            continue
        for pattern in RESULT_LINES:
            m = pattern.search(line)
            if m and m.group(0) not in found:
                found.append(m.group(0))
    return "; ".join(found)


def load(path):
    with open(path, encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def events(records, repo, include_bookkeeping):
    """Yields (kind, time, detail, extra) in file order."""
    pending = {}
    out = []
    for r in records:
        msg = r.get("message")
        if r.get("isSidechain") or not isinstance(msg, dict):
            continue
        time = r.get("timestamp", "")[11:16]
        content = msg.get("content")
        if r.get("type") == "user" and isinstance(content, str):
            out.append(["USER", time, one_line(content, 90), "", r])
            continue
        if not isinstance(content, list):
            continue
        for item in content:
            kind = item.get("type")
            if r.get("type") == "assistant" and kind == "text" and item["text"].strip():
                out.append(["SAY", time, one_line(item["text"], 90), "", item["text"]])
            elif r.get("type") == "assistant" and kind == "tool_use":
                name, args = item["name"], item.get("input", {})
                if name.startswith("mcp__ccd_turn__") and not include_bookkeeping:
                    continue
                if name == "Bash":
                    bg = " [background]" if args.get("run_in_background") else ""
                    row = ["RAN", time, one_line(shorten(args.get("command", ""), repo), 110) + bg, ""]
                elif name == "Read":
                    row = ["READ", time, shorten(args.get("file_path", ""), repo), ""]
                elif name == "Edit":
                    old = args.get("old_string", "").count("\n") + 1
                    new = args.get("new_string", "").count("\n") + 1
                    row = ["EDIT", time, f"{shorten(args.get('file_path', ''), repo)} (-{old} +{new} lines)", ""]
                elif name == "Write":
                    lines = args.get("content", "").count("\n")
                    row = ["WRITE", time, f"{shorten(args.get('file_path', ''), repo)} ({lines} lines)", ""]
                else:
                    row = ["TOOL", time, name, ""]
                row.append(args)
                out.append(row)
                pending[item["id"]] = row
            elif r.get("type") == "user" and kind == "tool_result":
                row = pending.get(item.get("tool_use_id"))
                if row is None:
                    continue
                body = item.get("content")
                if isinstance(body, list):
                    body = "\n".join(b.get("text", "") for b in body if isinstance(b, dict))
                body = body or ""
                notes = []
                if item.get("is_error"):
                    notes.append("ERROR: " + one_line(body, 70))
                if row[0] == "RAN":
                    summary = result_summary(body)
                    if summary:
                        notes.append(summary)
                row[3] = " | ".join(notes)
    return out


def select_turn(rows, prefix):
    start = next((i for i, r in enumerate(rows) if r[0] == "USER" and r[2].startswith(prefix)), None)
    if start is None:
        sys.exit(f"no prompt starts with {prefix!r}")
    end = next((i for i in range(start + 1, len(rows)) if rows[i][0] == "USER"), len(rows))
    return rows[start:end], start


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("session")
    parser.add_argument("--turn")
    parser.add_argument("--all", action="store_true")
    parser.add_argument("--last-say", action="store_true")
    parser.add_argument("--repo", default=os.getcwd(), help="repo root to strip from paths")
    opts = parser.parse_args()

    rows = events(load(opts.session), os.path.abspath(opts.repo), opts.all)
    offset = 0
    if opts.turn:
        rows, offset = select_turn(rows, opts.turn)

    for n, (kind, time, detail, extra, _) in enumerate(rows, start=offset + 1):
        line = f"{n:3}  {time}  {kind:<5}  {detail}"
        print(line + (f"\n{'':18}-> {extra}" if extra else ""))

    numbered = list(enumerate(rows, start=offset + 1))
    edits = [(n, r) for n, r in numbered if r[0] in ("EDIT", "WRITE")]
    code_edits = [(n, r) for n, r in edits if r[2].startswith("src/")]
    print()
    for label, group in (("last edit", edits), ("last edit under src/", code_edits)):
        if not group:
            print(f"{label}: none")
            continue
        n, r = group[-1]
        after = [(m, x) for m, x in numbered if m > n and x[0] == "RAN" and CHECK.search(x[2])]
        print(f"{label}: #{n} {r[2]}")
        print(f"  checks after it: {', '.join(f'#{m}' for m, _ in after) or 'NONE'}")
        for m, x in after:
            print(f"    #{m} {one_line(x[2], 80)}" + (f"  -> {x[3]}" if x[3] else ""))

    if opts.last_say:
        says = [r for r in rows if r[0] == "SAY"]
        print("\nlast reply in range:\n")
        print(shorten(says[-1][4], os.path.abspath(opts.repo)) if says else "(none)")


if __name__ == "__main__":
    main()
