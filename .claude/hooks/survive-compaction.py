#!/usr/bin/env python3
"""PreCompact: aim the cull.

Compaction drops most of the context in one go -- see
.claude/tools/compaction-cost.py for the current figures from this machine's own
session history. This hook spends its one lever, whose output becomes the
instructions for the compaction summary, on what the summary would otherwise
throw away first.

What it does NOT do: restate the rules. A project-root CLAUDE.md is re-read from
disk after a compaction and put back, so a hook that re-injects it adds nothing
and creates a second copy of the rules to fall out of step with the first -- the
exact failure this repo keeps having.

What it preserves instead is PROVENANCE. Every mistake made in this repo's long
sessions has been the same shape: not a forgotten rule, but a lost distinction
between what was actually run and what was merely believed. Counts corrected in a
commit message and not in the files. Tests called the durable part of the work
before anyone checked they could fail. An agent written to catch false claims,
shipped carrying two.

None of that is in CLAUDE.md, because none of it is a rule. It is what a session
learned about its own reliability, and it is what a summary written for brevity
discards first.

It never blocks. An earlier version blocked a manual /compact once when the tree
was dirty, to force a write-down. Two things killed that. Blocking an automatic
compaction that fired at the real context limit does not postpone anything -- the
underlying error surfaces and the request fails -- so it could only ever act on
manual compactions; and the measurement showed the session this hook was written
for compacted three times, all automatic, where the warning would have fired
exactly never, while the same history holds well over a hundred manual
compactions it would have interrupted. A guard that misses every case it was
built for and taxes the rest is not worth its round trip. The unrecorded files
are named in the summary instructions instead, which works on both triggers and
costs nothing.

Enforces sequence, not judgement: it cannot tell whether a finding matters, only
that anything still unwritten is about to stop being checkable.
"""
import json
import os
import subprocess
import sys
from pathlib import Path

# Documented cap for this hook's stdout; past it the output is truncated and a
# marker appended, which would silently cut the instructions in half. The block
# below is ~1KB, so the file list has room, but it is capped anyway.
#
# Counted in BYTES, and written as bytes, because this ran 23 over on Windows.
# Python's text mode translates every \n to \r\n here, so 9,999 characters left
# the process as 10,023 bytes -- the one thing the cap exists to prevent. The
# cap is also applied to the person's own block rather than to the whole string,
# so an over-long /compact instruction can never cut these instructions off
# mid-sentence; it gets a visible marker instead.
STDOUT_CAP = 10_000
TRUNCATION_MARKER = "\n[...truncated to fit the hook's output cap]\n"
MAX_FILES = 20

INSTRUCTIONS = """\
When summarising, keep the provenance of every claim, not just the claim.

Preserve specifically:
- Which assertions were VERIFIED BY RUNNING something, and what the command
  printed. A number without its command becomes folklore after one more
  compaction.
- Which were reasoned about but never checked. Say so explicitly for each.
- Any finding, bug or correction that has NOT yet been written to a file.
  Anything still only in the conversation is lost the moment you finish.
- Every count that appears in both the code and the prose (test totals above
  all), and that these must be re-read from the test results rather than
  carried forward from an earlier message.
- Corrections already made in this session, and what was wrong before them, so
  the same error is not re-introduced as if it were new.

Do not compress a verified result and an assumption into one confident
sentence. Where the session was wrong and said so, keep the correction; it is
worth more than the conclusion it replaced.
"""


def run(args):
    """A git call that never raises: a hook must not break the session."""
    try:
        p = subprocess.run(
            args, capture_output=True, text=True, timeout=10,
            cwd=repo_root(),
        )
        # rstrip, never strip: `git status --porcelain` encodes the status in
        # the first two columns, so a leading space is data. Stripping it
        # shifted the first line left by one and ate a character of the first
        # filename -- but only when that file was modified rather than
        # untracked, since `??` has no leading space. The first test passed for
        # exactly that reason.
        return p.stdout.rstrip("\n") if p.returncode == 0 else ""
    except Exception:
        return ""


def repo_root():
    """The repo this hook belongs to.

    CLAUDE_PROJECT_DIR is what settings.json already expands in the invocation,
    so prefer it. Counting directory levels up from __file__ works for the
    current layout but silently inspects a different repo if the hook moves, and
    resolve() follows symlinks, so a symlinked .claude/hooks would send the git
    calls somewhere else entirely. The fallback keeps the hook working if the
    variable is ever absent.
    """
    env = os.environ.get("CLAUDE_PROJECT_DIR")
    if env and Path(env).is_dir():
        return env
    return str(Path(__file__).resolve().parent.parent.parent)


def unrecorded(porcelain):
    """Paths that exist only in the working tree, so only in this session."""
    return [ln[3:].strip() for ln in porcelain.splitlines() if ln[:2].strip()]


def main():
    try:
        payload = json.load(sys.stdin)
    except Exception:
        payload = {}
    # json.load succeeding does not mean it returned an object: stdin of "auto"
    # or [1,2] parses fine and then AttributeErrors on .get, which exited 1 with
    # a traceback and NO instructions -- losing the hook's only real effect
    # while looking like it had run. The earlier version's comment promised this
    # could not happen; it guarded only the unparseable case.
    if not isinstance(payload, dict):
        payload = {}

    out = [INSTRUCTIONS]

    files = unrecorded(run(["git", "status", "--porcelain"]))
    if files:
        listed = "\n".join(f"  {f}" for f in files[:MAX_FILES])
        more = f"\n  ... and {len(files) - MAX_FILES} more" if len(files) > MAX_FILES else ""
        out.append(
            "\nThese files exist only in the working tree, so whatever this "
            "session learned about them is not yet checkable by anyone:\n"
            f"{listed}{more}\n"
            "Say in the summary what was established about them and how it was "
            "established.\n"
        )

    # A user who typed `/compact focus on the parser` meant it. This hook's
    # stdout BECOMES the summary instructions, so printing only its own block
    # would quietly discard theirs. Theirs goes last, where it is read as the
    # specific instruction over this file's general one.
    base = "".join(out)

    custom = payload.get("custom_instructions")
    tail = ""
    if isinstance(custom, str) and custom.strip():
        tail = (f"\nThe person asked specifically for this, which takes "
                f"precedence over the above:\n{custom.strip()}\n")

    text = fit(base, tail)
    # Bypass text mode: on Windows it would turn every \n into \r\n after the
    # measurement and push the result back over the cap.
    sys.stdout.flush()
    sys.stdout.buffer.write(encode(text))
    sys.stdout.buffer.flush()
    return 0


def fit(base: str, tail: str) -> str:
    """Join the two blocks within STDOUT_CAP bytes, cutting only the tail.

    The base is this file's own instructions and is tiny and known. The tail is
    whatever the person typed after /compact and is unbounded, so it is the
    part that gives way -- and it is marked where it was cut, rather than just
    stopping. If the base alone somehow exceeds the cap, it is cut too, since
    returning something is better than being truncated by the harness at a
    point of its choosing.
    """
    def nbytes(t: str) -> int:
        return len(encode(t))

    if nbytes(base) + nbytes(tail) <= STDOUT_CAP:
        return base + tail

    room = STDOUT_CAP - nbytes(base) - nbytes(TRUNCATION_MARKER)
    if room > 0:
        return base + clip_bytes(tail, room) + TRUNCATION_MARKER
    # No room even for the tail's marker, so the tail goes entirely. Say so
    # anyway: a silent drop is the failure this function exists to prevent.
    marked = nbytes(TRUNCATION_MARKER)
    return clip_bytes(base, STDOUT_CAP - marked) + TRUNCATION_MARKER


def encode(text: str) -> bytes:
    """UTF-8 bytes, surviving what json.load will hand over.

    `{"custom_instructions": "\ud800"}` parses into a lone surrogate, and
    plain .encode raises UnicodeEncodeError on it -- which exited 1 and printed
    NOTHING, losing this hook's only effect without a word. Exactly the class
    of hole the non-object guard above was added for.
    """
    return text.encode("utf-8", errors="replace")


def clip_bytes(text: str, limit: int) -> str:
    """Cut to at most [limit] bytes without splitting a character in half."""
    return encode(text)[:limit].decode("utf-8", errors="ignore")


if __name__ == "__main__":
    sys.exit(main())
