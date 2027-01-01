#!/usr/bin/env python3
"""Summarise suggestions.jsonl: accept rate, latency, and why we stayed quiet.

The plugin appends one JSON object per suggestion (and per deliberate silence) to
inline-fim/suggestions.jsonl in the IDE log directory. This reads that file and
prints the numbers the README quotes, so they are computed rather than recalled.

    python bench/accept_rate.py path/to/suggestions.jsonl

No dependencies; stdlib only.
"""

import argparse
import collections
import json
import sys


# Above this, a time to first token is a cold model or a queued request rather
# than a measurement of the plugin. Matches the README's "stalls over 1s".
STALL_MS = 1000


def pct(values, p):
    """Nearest-rank percentile: always an observed value, never interpolated.

    Deliberately NOT statistics.median. At these sample sizes -- ten to twenty
    -- an interpolated p50 reports a latency that nothing actually took, and
    every figure here is meant to be a thing that happened. The cost is that
    for an even count this returns one of the two middle samples rather than
    their mean, and which one depends on the count: round() breaks the exact
    .5 tie to even, so n=10 gives the upper middle and n=12 the lower.

    Four of the README's six "excluding stalls" figures would shift by 0.5 to
    4ms under statistics.median (re-derived 2026-12-31 by importing this
    module's own pct(); the 3ms that stood here was computed by a check that
    retyped the stall filter instead of importing it, and got 1.5ms). They are published under this convention;
    changing it silently would move numbers that are quoted as measurements.
    Note also that p95 IS the maximum for any n up to 20, so those two columns
    are not independent on a session this small.
    """
    if not values:
        return float("nan")
    ordered = sorted(values)
    k = max(0, min(len(ordered) - 1, int(round(p / 100 * len(ordered) + 0.5)) - 1))
    return ordered[k]


def ttft_of(record):
    """The record's time to first token, or None when it was never measured.

    A missing or null ttft_ms used to read as 0 through .get(key, 0) -- which
    made an unmeasured request a fast one, counted it as "not stalled", and let
    a null crash the comparison outright.
    """
    value = record.get("ttft_ms")
    return value if isinstance(value, (int, float)) else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("path")
    ap.add_argument("--by-language", action="store_true")
    args = ap.parse_args()

    shown, silent = [], []
    try:
        with open(args.path, encoding="utf-8") as fh:
            for n, line in enumerate(fh, 1):
                line = line.strip()
                if not line:
                    continue
                try:
                    rec = json.loads(line)
                except json.JSONDecodeError:
                    print(f"  (skipping malformed line {n})", file=sys.stderr)
                    continue
                (silent if rec.get("event") == "silent" else shown).append(rec)
    except FileNotFoundError:
        sys.exit(f"no telemetry at {args.path}\n"
                 "Use the plugin in the sandbox IDE first, then re-run.")

    if not shown and not silent:
        sys.exit("telemetry file is empty")

    accepted = [r for r in shown if r.get("event") == "accepted"]
    dismissed = [r for r in shown if r.get("event") == "dismissed"]

    print(f"suggestions shown : {len(shown)}")
    print(f"  accepted        : {len(accepted)}")
    print(f"  dismissed       : {len(dismissed)}")
    if shown:
        print(f"  ACCEPT RATE     : {100 * len(accepted) / len(shown):.1f}%")
    print(f"stayed silent     : {len(silent)}")

    if shown:
        offered = len(shown) + len(silent)
        print(f"  silence rate    : {100 * len(silent) / offered:.1f}% of opportunities")

    if silent:
        print("\nwhy we stayed quiet")
        for reason, count in collections.Counter(
            r.get("reason", "?") for r in silent
        ).most_common():
            print(f"  {reason:16s} {count:5d}  ({100 * count / len(silent):.1f}%)")

    live = [r for r in shown if not r.get("cached")]
    if live:
        timed = [r for r in live if ttft_of(r) is not None]
        ttft = [ttft_of(r) for r in timed]
        total = [r["total_ms"] for r in live
                 if isinstance(r.get("total_ms"), (int, float))]
        print(f"\nlatency, in-editor, {len(live)} uncached suggestions")
        print("                      p50        p95        max")
        if ttft:
            print(f"  time to first tok  {pct(ttft, 50):7.0f}ms {pct(ttft, 95):7.0f}ms {max(ttft):7.0f}ms")
        if total:
            print(f"  total              {pct(total, 50):7.0f}ms {pct(total, 95):7.0f}ms {max(total):7.0f}ms")

        # A stall is a cold model or a queued request, not the plugin being
        # slow, and one of them drags a p50 of a dozen samples around on its
        # own. The README quotes a stall count and both p50s with stalls taken
        # out, and for a while no committed script printed any of the three --
        # the README named this one, which printed neither. A number whose
        # provenance is a person's shell history is the thing this repo is
        # supposed to be against.
        # Counted over the TIMED requests, not every uncached one. An
        # unmeasured request is not a fast one, and "0 of 2" where both are
        # unmeasured reads as two requests that did not stall.
        if timed:
            stalled = [r for r in timed if ttft_of(r) > STALL_MS]
            label = f"stalls over {STALL_MS}ms".replace("1000ms", "1s")
            print(f"  {label:19s}{len(stalled):5d} of {len(timed)}")
            if len(timed) < len(live):
                print(f"    ({len(live) - len(timed)} more were never timed)")
            quick = [r for r in timed if ttft_of(r) <= STALL_MS]
            if stalled and quick:
                q_ttft = [ttft_of(r) for r in quick]
                q_total = [r["total_ms"] for r in quick
                           if isinstance(r.get("total_ms"), (int, float))]
                noun = "suggestion" if len(quick) == 1 else "suggestions"
                print(f"  excluding stalls, {len(quick)} {noun}")
                print(f"    time to first tok{pct(q_ttft, 50):7.0f}ms"
                      f" {pct(q_ttft, 95):7.0f}ms {max(q_ttft):7.0f}ms")
                if q_total:
                    if len(q_total) < len(quick):
                        print(f"    total, {len(q_total)} of them")
                    else:
                        print("    total            ", end="")
                    print(f"{pct(q_total, 50):7.0f}ms"
                          f" {pct(q_total, 95):7.0f}ms {max(q_total):7.0f}ms")

    cached = [r for r in shown if r.get("cached")]
    if shown:
        print(f"\ncache hits        : {len(cached)} / {len(shown)} shown "
              f"({100 * len(cached) / len(shown):.1f}%)")

    trunc = [r for r in shown if r.get("truncated")]
    if shown:
        print(f"truncated to cap  : {len(trunc)} / {len(shown)} "
              f"({100 * len(trunc) / len(shown):.1f}%)")

        # `truncated` conflates two different things: hitting the line cap, and
        # being cut at a dedent. The README carries a "true range" row for that
        # reason. `hit_line_cap` and `trimmed_by_dedent` were added to the record
        # to settle it -- and then nothing read them, here or anywhere, so the
        # ambiguity stayed in the README while the data to resolve it was being
        # written every request. A field measured and never consumed is the same
        # defect as a figure with no provenance, from the other end.
        #
        # THE KEYS ARE snake_case. The first version of this block read
        # `hitLineCap`, the Kotlin field name, while Telemetry.kt writes
        # `hit_line_cap` (as it writes `prefix_chars`, `ttft_ms` -- every key in
        # the file). So it printed "not recorded" for every capture, including
        # ones carrying the fields, and the commit that added it claimed the gap
        # was closed. A reader and a writer that disagree on a name fail by
        # reporting nothing, which reads exactly like having nothing to report.
        #
        # Both fields are required, not either. Keying on one of them lets a
        # record that carries `hit_line_cap` alone print "cut at a dedent: 0",
        # and a hard zero for a field that was never written is the claim this
        # whole block exists to avoid making.
        SPLIT_FIELDS = ("hit_line_cap", "trimmed_by_dedent")
        with_split = [r for r in trunc if all(f in r for f in SPLIT_FIELDS)]
        if not with_split:
            print("  of those, cap vs dedent: not recorded "
                  "(these captures predate hit_line_cap/trimmed_by_dedent)")
        else:
            cap = sum(1 for r in with_split if r.get("hit_line_cap"))
            dedent = sum(1 for r in with_split if r.get("trimmed_by_dedent"))
            print(f"  of those, hit the line cap : {cap} / {len(with_split)}")
            print(f"  of those, cut at a dedent  : {dedent} / {len(with_split)}")
            if cap + dedent != len(with_split):
                # The two are meant to be exclusive and exhaustive over the
                # truncated set; if they are not, say so rather than letting the
                # two lines above imply a split that does not add up.
                print(f"    (the two do not add to {len(with_split)}: the "
                      f"provider's exclusivity rule has changed)")
            if len(with_split) < len(trunc):
                print(f"    ({len(trunc) - len(with_split)} truncated records "
                      f"do not carry both fields and are not counted above)")

    if shown:
        lines = [r.get("suggestion_lines", 0) for r in shown]
        print(f"suggestion lines  : p50={pct(lines, 50):.0f}  p95={pct(lines, 95):.0f}")

    if shown and dismissed:
        print("\ndismissal reasons")
        for ft, count in collections.Counter(
            r.get("finish_type", "?") for r in dismissed
        ).most_common():
            print(f"  {ft:20s} {count:5d}")

    if args.by_language and shown:
        print("\nby language")
        langs = collections.defaultdict(lambda: [0, 0])
        for r in shown:
            bucket = langs[r.get("language", "?")]
            bucket[0] += 1
            bucket[1] += r.get("event") == "accepted"
        for lang, (n, acc) in sorted(langs.items(), key=lambda kv: -kv[1][0]):
            print(f"  {lang:16s} {acc:4d}/{n:<4d}  {100 * acc / n:5.1f}%")


if __name__ == "__main__":
    main()
