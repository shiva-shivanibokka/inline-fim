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
# The optional leading group covers multi-module paths like ":app:test".
TEST_TASK = re.compile(r"^>\s+Task\s+(?::[\w.-]+)*:test(?=\s|$)(.*)$", re.MULTILINE)

# Verdicts that mean the task produced nothing. Anything else on that line --
# including nothing at all, which is what a real run prints -- means it worked.
SKIP_VERDICTS = frozenset({"UP-TO-DATE", "FROM-CACHE", "NO-SOURCE", "SKIPPED"})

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

    response = event.get("tool_response")
    if isinstance(response, dict):
        output = f"{response.get('stdout', '')}\n{response.get('stderr', '')}"
    else:
        output = str(response or "")

    verdicts = [m.group(1).strip() for m in TEST_TASK.finditer(output)]
    if not verdicts:
        # No test task line at all: the output says nothing either way, so
        # there is no claim to object to.
        return 0
    if any(v not in SKIP_VERDICTS for v in verdicts):
        # At least one test task did real work. Cached siblings alongside it
        # are not a phantom run.
        return 0
    verdict = verdicts[0]

    sys.stderr.write(
        f"The test task did no work: gradle reported `:test {verdict}`.\n"
        f"\n"
        f"Zero tests ran. BUILD SUCCESSFUL here means the cache was warm, not\n"
        f"that anything passed, and stale test classes can survive behind it.\n"
        f"Do not record this as tests passing.\n"
        f"\n"
        f"To actually run them:\n"
        f"\n"
        f"    ./gradlew clean test --rerun-tasks\n"
        f"\n"
        f"A real run takes tens of seconds. If it finished in under ten, it\n"
        f"did not run.\n"
    )
    return 2


if __name__ == "__main__":
    sys.exit(main())
