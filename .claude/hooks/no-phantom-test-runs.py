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

Enforces sequence, not judgement: it cannot tell whether the code is correct,
only whether the check actually ran.
"""
import json
import re
import sys

# ":test" and then a skip verdict. Written with a word boundary on purpose:
# ":testClasses UP-TO-DATE" is normal and harmless, and matching it would make
# this hook cry wolf on every single run. A hook that cries wolf gets switched
# off, which is worse than no hook.
SKIPPED = re.compile(r":test\s+(UP-TO-DATE|FROM-CACHE|NO-SOURCE|SKIPPED)")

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

    if event.get("tool_name") != "Bash":
        return 0

    command = (event.get("tool_input") or {}).get("command") or ""
    if "gradlew" not in command or not ASKS_FOR_TESTS.search(command):
        return 0

    # --rerun-tasks forces real work, so there is nothing to warn about.
    if "--rerun-tasks" in command:
        return 0

    response = event.get("tool_response")
    if isinstance(response, dict):
        output = f"{response.get('stdout', '')}\n{response.get('stderr', '')}"
    else:
        output = str(response or "")

    verdict = SKIPPED.search(output)
    if not verdict:
        return 0

    sys.stderr.write(
        f"The test task did no work: gradle reported `:test {verdict.group(1)}`.\n"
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
