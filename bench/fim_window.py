#!/usr/bin/env python3
"""The plugin's context window, ported once.

Every bench script needs the same window the plugin builds, and for a while
each had its own copy of it. Both copies then missed two fixes to the Kotlin --
b33d691 and 14969a2 -- and latency.py's copy went on promising "Port of
buildContext() in FimEngine.kt. Keep the two in step." (offline_eval.py's made
no such promise, and drifted just the same.) They measured a window the plugin
had stopped building, in exactly the cases those fixes were about. One copy,
here, so there is one thing to update.

Run this file to check the port against the Kotlin's own fixtures:

    python bench/fim_window.py

The cases are lifted from FimContextTest.kt with their expected values. They do
not prove the port matches -- only Kotlin can do that -- but they fail loudly
if the port is changed away from what those tests pin.

TWO THINGS THAT ARE EASY TO GET WRONG, both of which the old copies did:

1. Kotlin's lastIndexOf(char, startIndex) searches backwards from startIndex
   INCLUSIVE. Python's rfind(ch, 0, end) stops before `end`. So the Python needs
   end + 1, or it misses a newline sitting exactly on the bound. This is not
   theoretical. Sweeping every text of up to 7 characters over {a, newline},
   every caret and five window sizes -- 44,800 windows -- the exclusive form
   the old copies used differs in 2,760 of them. It takes a blank line at the
   suffix bound, which real code is full of. (An earlier note here said 18,855,
   which was the same measurement over a three-character alphabet. Correct for
   that sweep, wrong for the one it described.)

2. The snap is discarded when it would REACH the caret, not only when it would
   pass it. Landing exactly on the caret empties that side of the window just as
   surely, and is the commoner case: caret at column 0, or at the end of a line,
   with that line as long as the window or longer.
"""

# Must match FimEngine.kt.
PREFIX_CHARS = 3000
SUFFIX_CHARS = 1000


def snap_forward_to_line(text, frm):
    """Move [frm] on to the start of the next whole line."""
    if frm <= 0:
        return 0
    nl = text.find("\n", frm)
    return frm if nl < 0 else nl + 1


def snap_backward_to_line(text, to):
    """Move [to] back to the end of the last whole line."""
    if to >= len(text):
        return len(text)
    nl = text.rfind("\n", 0, to + 1)   # + 1: Kotlin's startIndex is inclusive
    return to if nl < 0 else nl


def build_context(text, caret, prefix_chars=PREFIX_CHARS,
                  suffix_chars=SUFFIX_CHARS, suffix_from=None):
    """(prefix, suffix) around [caret], as FimEngine.buildContext builds them.

    [suffix_from] exists for offline_eval, which holds out the rest of the
    caret's line and starts the suffix at the next one so the model cannot read
    the answer. The plugin itself always leaves it at the caret.
    """
    if suffix_from is None:
        suffix_from = caret

    raw_start = max(caret - prefix_chars, 0)
    snapped_start = snap_forward_to_line(text, raw_start)
    start = raw_start if snapped_start >= caret else snapped_start

    raw_end = min(suffix_from + suffix_chars, len(text))
    snapped_end = snap_backward_to_line(text, raw_end)
    end = raw_end if snapped_end <= suffix_from else snapped_end

    return text[start:caret], text[suffix_from:end]


def _self_test():
    # Cases 1-5: FimContextTest.kt's fixtures and their asserted results.
    text = "fun a() {\n" + " " * 40 + "val x = compute()\n}\n"
    caret = text.index("compute()") + len("compute(")
    prefix, _ = build_context(text, caret, 6, 200)
    assert len(prefix) == 6, f"deeper than window: {prefix!r}"
    assert prefix.strip(), f"must be real text: {prefix!r}"

    text = "val a = 1\n" + "x = [" + ", ".join(str(i) for i in range(1, 401)) + "]\n"
    caret = text.index("x = [") + len("x = [")
    _, suffix = build_context(text, caret, 200, 50)
    assert len(suffix) == 50, f"longer than suffix window: {len(suffix)}"

    text = "a" * 20 + "\n" + "val x = 1\n"
    caret = text.index("val")
    assert caret == 21
    prefix, _ = build_context(text, caret, 6, 200)
    assert prefix == "aaaaa\n", f"start of line: {prefix!r}"

    text = "val a = 1\n" + "b" * 400
    caret = text.index("\n")
    assert caret == 9
    prefix, suffix = build_context(text, caret, 200, 50)
    assert len(suffix) == 50, f"end of line: {len(suffix)}"
    assert prefix == "val a = 1", f"end of line prefix: {prefix!r}"

    text = "fun a() {\n    val x = 1\n}\n"
    assert build_context(text, len(text) // 2, 0, 0) == ("", "")

    # offline_eval's shape: the suffix starts at the next line.
    text = "one\ntwo\nthree\n"
    prefix, suffix = build_context(text, 7, 3000, 1000, suffix_from=8)
    assert prefix == "one\ntwo", f"{prefix!r}"
    assert suffix == "three\n", f"{suffix!r}"

    # The two cases below have no Kotlin counterpart, and that is the point.
    # Everything above is transcribed from FimContextTest, so it pins only what
    # Kotlin already pins -- and the two things THIS file introduced are
    # exactly the two Kotlin cannot pin. A review reverted each candidate
    # regression in turn: the >= and <= guards were caught by the cases above,
    # these two were not caught by anything.

    # The inclusive rfind. With the exclusive form this returns ("", "a").
    assert build_context("a\n\n", 0, 200, 2) == ("", "a\n"), \
        "snap_backward_to_line needs Kotlin's inclusive startIndex"

    # The end guard compares against suffix_from, not caret. Against caret this
    # returns ("", "") -- a snapped end past the caret but before suffix_from
    # empties the suffix anyway, which is the collapse the guard exists for.
    assert build_context("a\na", 0, 200, 1, suffix_from=1) == ("", "\n"), \
        "the end guard must compare against suffix_from"

    print("fim_window: all cases pass")


if __name__ == "__main__":
    _self_test()
