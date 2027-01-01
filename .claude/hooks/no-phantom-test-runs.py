#!/usr/bin/env python3
"""PostToolUse guard: a test run that executed nothing is not evidence.

CLAUDE.md asks for --rerun-tasks. This exists because asking does not work.

gradle.properties turns on both the configuration cache and the build cache, so
`./gradlew test` on an unchanged tree prints

    > Task :test UP-TO-DATE
    BUILD SUCCESSFUL in 1s

having run zero tests, and `clean test` prints `:test FROM-CACHE` in 4s and
likewise runs none. Both look exactly like success. On 21 Dec an edit in this
repo was "verified" this way and then failed with NoSuchMethodError against code
that was perfectly fine -- stale test classes behind a green build.

What this hook does NOT do: forbid the cached run. It is useful, and CLAUDE.md
says so. The hook objects only to the *conclusion* -- it fires when a command
that asked for tests produced a run in which the test task did no work, and says
so plainly, so the next line of reasoning cannot be "tests pass".

It decides from the OUTPUT, never from the command. The first version asked
whether the command contained --rerun-tasks and stayed silent if it did, which
is unsound twice over: `echo remember --rerun-tasks; ./gradlew test` switched
the guard off without running anything, and a command that mentioned the flag
anywhere -- including in a comment, or in an earlier half of a `&&` chain --
disabled it for the cached half that followed. What the flag was standing in
for is "did a test task really execute", and gradle says that directly.

So: every `> Task ...:test` line in the output is read with its verdict, and the
hook is silent if ANY of them ran. That also stops it crying wolf on a
multi-module build, where `:core:test UP-TO-DATE` sits beside an `:app:test`
that genuinely ran 41 tests -- the first version called that zero tests.

Enforces sequence, not judgement: it cannot tell whether the code is correct,
only whether the check actually ran.

Exit 2 is deliberate. Exit 1 does NOT block in Claude Code -- it is a plain
failure the model never sees -- so every unexpected input is steered to 0 or 2
and never allowed to raise. A guard that dies quietly is worse than no guard,
because its silence reads as approval.
"""
import json
import re
import sys

# A gradle task line for a test task, with whatever verdict follows it. The
# lookahead is what keeps ":testClasses UP-TO-DATE" and ":compileTestKotlin"
# out: the task path has to END at "test". Those lines are normal on every run,
# and matching them would make this hook cry wolf constantly. A hook that cries
# wolf gets switched off, which is worse than no hook.
#
# The optional leading group covers multi-module paths like ":app:test". The
# leading \s* is not cosmetic: gradle indents this line under some consoles, and
# an anchored "^>" missed every one of those.
TEST_TASK = re.compile(
    r"^\s*>\s+Task\s+((?::[\w.-]+)*:test)(?=\s|$)(.*)$", re.MULTILINE)

# Verdicts that mean the task produced nothing. Anything else on that line --
# including nothing at all, which is what a real run prints -- means it worked.
SKIP_VERDICTS = frozenset({"UP-TO-DATE", "FROM-CACHE", "NO-SOURCE", "SKIPPED"})

# Where one gradle invocation ends. A single Bash call can hold several, and
# each has to be judged on its own: see split_runs.
BUILD_END = re.compile(r"^\s*BUILD (?:SUCCESSFUL|FAILED)", re.MULTILINE)

# Gradle's rich console wraps these lines in colour. Stripped before matching,
# because an escape sequence in front of the ">" defeated the line anchor.
ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]")

# Tasks that pull the test task in. `build` and `check` run tests too, so a
# phantom run hides behind them just as well as behind `test`.
ASKS_FOR_TESTS = re.compile(r"\b(test|check|build)\b")


def main() -> int:
    # Never block on our own failure. A guard that fails closed on malformed
    # input blocks every unrelated command in the repo.
    try:
        event = json.load(sys.stdin)
    except Exception:
        return 0

    # Valid JSON is not necessarily an object. Stdin of `"auto"` or `[1,2]`
    # parses fine and then raises AttributeError on .get, which exits 1 -- and
    # exit 1 does not block, so the guard would vanish without a word. The
    # sibling hook hit this first; the fix was not carried across until a
    # review found the same hole here.
    if not isinstance(event, dict):
        return 0

    if event.get("tool_name") != "Bash":
        return 0

    tool_input = event.get("tool_input")
    if not isinstance(tool_input, dict):
        return 0
    command = tool_input.get("command")
    if not isinstance(command, str):
        return 0
    if "gradlew" not in command or not ASKS_FOR_TESTS.search(command):
        return 0

    output = ANSI.sub("", read_output(event.get("tool_response")))

    # Judge each gradle invocation separately. Taking the whole output at once
    # was the first rewrite's mistake: in `./gradlew test --rerun-tasks &&
    # ./gradlew test`, or any two invocations in one call, a genuine run in the
    # first masked a phantom run in the second -- which is the very shape the
    # rewrite claimed to fix, and the old command-sniffing version caught it.
    # A run is phantom when it has test task lines and every one of them is a
    # skip verdict; cached siblings beside a task that did work are fine.
    for run in split_runs(output):
        results = [(m.group(1), verdict_of(m.group(2))) for m in TEST_TASK.finditer(run)]
        if not results:
            # No test task line in this invocation: it says nothing either
            # way, so there is no claim to object to.
            continue
        if any(v not in SKIP_VERDICTS for _, v in results):
            continue
        reported = ", ".join(f"`{task} {v}`" for task, v in results)
        break
    else:
        return 0

    sys.stderr.write(
        f"The test task did no work: gradle reported {reported}.\n"
        f"\n"
        f"Zero tests ran. BUILD SUCCESSFUL here means the cache was warm, not\n"
        f"that anything passed, and stale test classes can survive behind it.\n"
        f"Do not record this as tests passing.\n"
        f"\n"
        f"To actually run them:\n"
        f"\n"
        f"    ./gradlew test --rerun\n"
        f"\n"
        f"`--rerun` re-runs this task only; `--rerun-tasks` re-runs the whole\n"
        f"build including compilation, which you want only when chasing a\n"
        f"stale compile. Measured here: 24s against 1s for the cached no-op.\n"
        f"\n"
        f"A real run takes tens of seconds. If it finished in under ten, it\n"
        f"did not run.\n"
    )
    return 2


def read_output(response) -> str:
    """Whatever the harness put in tool_response, as text.

    A list response used to reach the matcher as its repr -- `['> Task ...']`
    -- whose leading bracket defeated the line anchor, so a phantom run inside
    one was missed. Joined element-wise instead.
    """
    if isinstance(response, dict):
        return f"{response.get('stdout', '')}\n{response.get('stderr', '')}"
    if isinstance(response, (list, tuple)):
        return "\n".join(str(x) for x in response)
    return str(response or "")


def split_runs(output: str):
    """One string per gradle invocation, split after each BUILD line."""
    runs, start = [], 0
    for m in BUILD_END.finditer(output):
        runs.append(output[start:m.end()])
        start = m.end()
    tail = output[start:]
    if tail.strip():
        runs.append(tail)
    return runs or [output]


def verdict_of(trailing: str) -> str:
    """The verdict token after a task name, normalised.

    Only the first word, upper-cased: gradle has printed `UP-TO-DATE (cached)`,
    and comparing the whole remainder against the set treated any unrecognised
    trailing text as real work -- failing open on every format not anticipated.
    """
    words = trailing.strip().split()
    return words[0].upper() if words else ""


if __name__ == "__main__":
    sys.exit(main())
