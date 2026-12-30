#!/usr/bin/env python3
"""What compaction actually costs, measured from this machine's session history.

NOT a benchmark of the plugin. The scripts in bench/ measure the completion path
-- the model round trip, the acceptance rate, generation throughput. This one
measures the harness that path was built with, by reading the session
transcripts Claude Code writes to disk. It is here because the PreCompact hook
next door makes a claim about how much context a compaction drops, and a claim
like that should come with the command that produced it.

What it can show: how often compaction happened, how much context each event
dropped, how long it took, and how much of each session ran on a summary rather
than on the real transcript.

What it cannot show: whether the work got worse afterwards. That needs judgement
about the content, not arithmetic over token counts, so this does not pretend to
it. The honest use is to size the problem, not to prove harm.

Counting, and why it is not just "every boundary record found":

    Claude Code re-appends prior history when a session is resumed or forked, so
    the SAME compaction boundary appears many times -- in one transcript 121
    records were 16 real events. Counting records rather than events overstated
    the total by roughly 2.6x, and the duplication was visible in this script's
    own output as the same "7,364 -> 17,871" line printed twice before anyone
    noticed. Events are therefore de-duplicated on uuid, globally.

    Almost all of that repetition is WITHIN a single file. Only a couple of
    uuids appear in two different files at all. This docstring used to claim
    "79 uuids recur across different session files entirely", which is wrong by
    about two orders of magnitude and contradicted CLAUDE.md, which had it
    right; 79 was most likely the count of uuids that recur inside their own
    file. No exact figure is quoted now, because this script reads the live
    transcript directory and every number it describes grows with it -- a count
    written into a comment here is stale the next time anyone works in this
    repo. Run the script if you want today's.

Usage:
    python .claude/tools/compaction-cost.py
    python .claude/tools/compaction-cost.py --project FINANCE
    python .claude/tools/compaction-cost.py --per-event
    python .claude/tools/compaction-cost.py --roots /some/other/projects
"""
import argparse
import json
import statistics
from collections import Counter
from pathlib import Path

# Claude Code writes one JSONL per session under a per-working-directory folder.
# The desktop app uses a sibling root; both are read when both exist, because
# reading only the first understated the event count by 94%.
ROOTS = [Path.home() / ".claude" / "projects",
         Path.home() / ".claude-confer" / "projects"]


def sessions(roots, needle):
    """Session transcripts, with their matching state.

    Only `*/*.jsonl` -- one level down. Subagent transcripts live deeper, under
    `<session>/subagents/`, and are deliberately excluded: a subagent's context
    is its own, and counting its compactions alongside the parent's would mix
    two different things.
    """
    matched = total = 0
    for root in roots:
        if not root.is_dir():
            continue
        for f in sorted(root.glob("*/*.jsonl")):
            total += 1
            if needle and needle.lower() not in str(f).lower():
                continue
            matched += 1
            yield f
    yield (matched, total)


def collect(roots, needle):
    """Every distinct compaction event, keyed by uuid."""
    events, per_session, files_seen, counts = {}, {}, 0, (0, 0)
    for item in sessions(roots, needle):
        if isinstance(item, tuple):
            counts = item
            break
        f = item
        files_seen += 1
        try:
            lines = f.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            continue
        first_at = None
        file_uids = set()
        for i, line in enumerate(lines):
            # Cheap substring test first: these files run to tens of thousands
            # of records and parsing every one takes minutes, not seconds.
            if "compact_boundary" not in line:
                continue
            try:
                rec = json.loads(line)
            except ValueError:
                continue
            # A line can parse and still not be an object: one list-valued
            # line containing the substring used to kill the whole run with an
            # AttributeError. A truncated line is already handled -- json
            # raises ValueError and we skip -- but this one does not.
            if not isinstance(rec, dict):
                continue
            meta = rec.get("compactMetadata")
            if not isinstance(meta, dict) or not meta:
                continue
            if first_at is None:
                first_at = i
            uid = rec.get("uuid")
            if uid:
                file_uids.add(uid)
            key = uid or f"{f}:{i}"
            events.setdefault(key, {
                "project": f.parent.name,
                "trigger": meta.get("trigger"),
                "pre": meta.get("preTokens"),
                "post": meta.get("postTokens"),
                "ms": meta.get("durationMs"),
            })
        if first_at is not None and lines:
            # The events are de-duplicated on uuid, so this denominator has to
            # be too, or a de-duplicated numerator sits beside a duplicated one
            # and "events per session" means nothing.
            #
            # Two files belong to the same session when they share ANY event,
            # not when they share their FIRST. That was the first attempt, and
            # the data refutes it: on this machine the one pair of overlapping
            # files shares a single uuid which is the parent's LAST compaction
            # and the child's first, so matching on first uuids merged nothing
            # at all. Union-find below, over every uuid.
            #
            # Measured in RECORDS: a proxy for "how much of the session", not
            # a measure of tokens or time.
            share = 100 * (len(lines) - first_at) // len(lines)
            per_session[str(f)] = (len(lines), share, file_uids)
    return events, merge_sessions(per_session), counts


def merge_sessions(per_file):
    """Collapse files that share any event into one session each.

    Claude Code re-appends prior history when a session is resumed or forked,
    so one session can span several transcript files. Each group keeps the
    share from its longest file -- the furthest that session actually got.
    """
    parent = {}

    def find(x):
        parent.setdefault(x, x)
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    def union(a, b):
        ra, rb = find(a), find(b)
        if ra != rb:
            parent[ra] = rb

    owner = {}
    for path, (_, _, uids) in per_file.items():
        find(path)
        for u in uids:
            if u in owner:
                union(path, owner[u])
            else:
                owner[u] = path

    best = {}
    for path, (nlines, share, _) in per_file.items():
        root = find(path)
        if root not in best or nlines > best[root][0]:
            best[root] = (nlines, share)
    return {root: share for root, (_, share) in best.items()}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--project", default="", help="only sessions whose path contains this")
    ap.add_argument("--per-event", action="store_true", help="list every event")
    ap.add_argument("--roots", nargs="+", help="override the transcript roots")
    args = ap.parse_args()

    roots = [Path(r) for r in args.roots] if args.roots else ROOTS
    live = [r for r in roots if r.is_dir()]
    if not live:
        print("No transcript directory found. Looked in:")
        for r in roots:
            print(f"  {r}")
        return 1

    events, per_session, (matched, scanned) = collect(live, args.project)

    print("Read:")
    for r in live:
        print(f"  {r}")
    if args.project:
        print(f"  filter {args.project!r}: {matched} of {scanned} transcripts matched")
    print()

    if not events:
        # Distinguishing these two matters: the earlier version printed the
        # second message for both, so `--project <anything that matches nothing>`
        # asserted a substantive finding about the whole machine.
        if args.project and not matched:
            print(f"No transcript matched {args.project!r}, so there is nothing to")
            print("measure. This says nothing about the machine; widen the filter.")
            return 1
        print("No compaction found in any session read.")
        print("That is a real result: no session has yet grown large enough to")
        print("be summarised.")
        return 0

    rows = list(events.values())
    print(f"Compaction events: {len(rows)}  in {len(per_session)} sessions"
          f"  across {len({r['project'] for r in rows})} projects\n")

    for k, v in Counter(r["trigger"] for r in rows).most_common():
        print(f"  {v:>4}  {k}")
    trig = Counter(r["trigger"] for r in rows)
    if trig.get("manual", 0) > trig.get("auto", 0):
        print("\n  Mostly manual: compaction is being managed by hand, which is")
        print("  a strategy, just an unwritten one.")

    # isinstance, not `is not None`: a string token value raised TypeError on
    # the comparison and took the whole run with it. Claude Code writes ints,
    # but "parses but is the wrong shape" is the family of bug this file keeps
    # being bitten by, and the outer isinstance(rec, dict) only covers the
    # outermost layer of it.
    sized = [(r["pre"], r["post"]) for r in rows
             if isinstance(r["pre"], int) and isinstance(r["post"], int)
             and r["pre"] > 0]
    drops = [(a, b) for a, b in sized if b <= a]
    grew = [(a, b) for a, b in sized if b > a]
    if drops:
        pct = sorted(100 * (a - b) / a for a, b in drops)
        print(f"\n  Context dropped per event:"
              f"  min {pct[0]:.0f}%"
              f"  median {statistics.median(pct):.0f}%"
              f"  max {pct[-1]:.0f}%")
        print(f"  Largest single drop: {max(a - b for a, b in drops):,} tokens")
        print(f"  Dropped in total:    {sum(a - b for a, b in drops):,} tokens")
    if grew:
        # Kept separate rather than averaged in. Folding them into the same
        # figure produced a negative "minimum drop", which reads as a broken
        # script and hides a real finding.
        print(f"\n  Events that made the context BIGGER: {len(grew)}")
        for a, b in sorted(grew)[:4]:
            print(f"    {a:,} -> {b:,} tokens")
        print("    Compacting a small session is not free: the summary plus the")
        print("    rules reloaded from disk can outweigh what was there.")

    # `is not None`, not truthiness, for the same reason as postTokens below:
    # a durationMs of 0 is a measurement, not a missing value.
    spent = [r["ms"] for r in rows if isinstance(r["ms"], int)]
    if spent:
        print(f"\n  Time spent compacting: {sum(spent) / 60000:.0f} min"
              f"  (median {statistics.median(spent) / 1000:.0f}s per event)")

    if per_session:
        share = sorted(per_session.values())
        print(f"\n  Share of a session's RECORDS that come after its first"
              f" compaction: median {statistics.median(share):.0f}%"
              f"  ({len(share)} sessions)")
        print("  A proxy for how much of the work ran on a summary rather than")
        print("  on what was actually said and run. Records, not tokens or time.")

    print("\n  Compactions per project:")
    for proj, n in Counter(r["project"] for r in rows).most_common():
        print(f"    {n:>3}x  {proj[:60]}")

    if args.per_event:
        print("\n  Every event:")
        print(f"    {'trigger':<9}{'pre':>10}{'post':>9}{'dropped':>9}")
        for r in rows:
            # `is None`, not truthiness: postTokens == 0 is a total drop, the
            # largest event there can be, and a truthiness test dropped it from
            # the itemisation while the summary above still counted it.
            if not (isinstance(r["pre"], int) and isinstance(r["post"], int)):
                continue
            if r["pre"] <= 0:
                continue
            if r["post"] > r["pre"]:
                # Context GREW. The summary above separates these out, because
                # folding them in produces a negative "minimum drop" that reads
                # as a broken script; printing one here would read the same.
                print(f"    {str(r['trigger']):<9}{r['pre']:>10,}{r['post']:>9,}"
                      f"{'GREW':>9}")
                continue
            d = 100 * (r["pre"] - r["post"]) // r["pre"]
            print(f"    {str(r['trigger']):<9}{r['pre']:>10,}{r['post']:>9,}{d:>8}%")

    print("\n  Counts only sessions still on disk, excludes subagent")
    print("  transcripts, de-duplicates events on uuid, and says nothing about")
    print("  whether the output got worse.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
