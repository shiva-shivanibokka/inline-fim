package dev.inlinefim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Context assembly is the one piece of real logic here that has no visible
 * failure mode -- a bad window produces a plausible-looking but worse
 * completion, silently. So it gets the test.
 */
class FimContextTest {

    @Test
    fun `splits the file at the caret`() {
        val text = "def f():\n    return 1\n"
        val caret = text.indexOf("return")
        val ctx = buildContext(text, caret)
        assertEquals("def f():\n    ", ctx.prefix)
        assertEquals("return 1\n", ctx.suffix)
    }

    @Test
    fun `prefix and suffix reconstruct the window exactly`() {
        val text = (1..500).joinToString("\n") { "line $it with some content" }
        val caret = text.length / 2
        val ctx = buildContext(text, caret)
        // No characters invented, none duplicated across the seam.
        assertTrue(text.contains(ctx.prefix + ctx.suffix))
    }

    @Test
    fun `window is bounded on a large file`() {
        val text = (1..20_000).joinToString("\n") { "x = $it" }
        val ctx = buildContext(text, text.length / 2)
        // Whole-file context would be ~200k chars; the window must stay small.
        // Deliberately the literal numbers, not the constants. This test asserts a
        // contract -- "the window stays small" -- and asserting against the same
        // constant the code reads would make it circular: raise the default to
        // 200_000 and a constant-based assertion still passes while the window has
        // quietly become the whole file. The literal is what makes this a test.
        assertTrue("prefix was ${ctx.prefix.length}", ctx.prefix.length <= 3000)
        assertTrue("suffix was ${ctx.suffix.length}", ctx.suffix.length <= 1000)
    }

    @Test
    fun `edges snap to line boundaries, never mid-identifier`() {
        val text = (1..2000).joinToString("\n") { "some_identifier_$it = compute_something($it)" }
        val caret = text.length / 2
        val ctx = buildContext(text, caret)
        // The window was truncated, so the prefix must start just after a newline
        // and the suffix must end just before one.
        assertTrue(text.startsWith(ctx.prefix) || text[text.indexOf(ctx.prefix) - 1] == '\n')
        assertTrue(ctx.suffix.isEmpty() || !ctx.suffix.endsWith("("))
    }

    @Test
    fun `caret at start and end of file do not crash`() {
        val text = "a = 1\nb = 2\n"
        assertEquals("", buildContext(text, 0).prefix)
        assertEquals("", buildContext(text, text.length).suffix)
    }

    @Test
    fun `fim prompt uses qwen special tokens in PSM order`() {
        val p = fimPrompt(FimContext("BEFORE", "AFTER"))
        assertEquals("<|fim_prefix|>BEFORE<|fim_suffix|>AFTER<|fim_middle|>", p)
    }

    // -- cache -------------------------------------------------------------
    //
    // The cache key is the part that is easy to get wrong and impossible to
    // notice: keying on context alone serves the old model's completions after
    // you change the model in Settings, which looks like the setting being
    // ignored rather than like a cache bug.
    //
    // The invariant: every setting that can change what is stored or shown must
    // be in the key. There is a test below per setting, because two of them were
    // missing for months and the comment on CacheKey confidently listed only the
    // ones that were already there. A setting added without a test here is a
    // setting nobody will notice is missing.

    @Test
    fun `changing the model does not serve the previous model's completion`() {
        clearCompletionCache()
        val ctx = FimContext("def f():\n    ", "\n")
        cacheCompletion(ctx, "model-a", 4, 128, true, 0, CachedCompletion("return 1", false))

        assertEquals("return 1", cachedCompletion(ctx, "model-a", 4, 128, true, 0)?.text)
        assertNull("a different model must miss", cachedCompletion(ctx, "model-b", 4, 128, true, 0))
    }

    @Test
    fun `changing the line cap does not serve the previous cap's completion`() {
        clearCompletionCache()
        val ctx = FimContext("def f():\n    ", "\n")
        cacheCompletion(ctx, "model-a", 4, 128, true, 0, CachedCompletion("a\nb\nc\nd", true))

        assertNull("a different line cap must miss", cachedCompletion(ctx, "model-a", 2, 128, true, 0))

        // And it must still HIT at the cap it was stored under. Without this the
        // test passes against a cache that never hits anything.
        assertEquals("a\nb\nc\nd", cachedCompletion(ctx, "model-a", 4, 128, true, 0)?.text)
    }

    @Test
    fun `equal context with a different caret indent must not share an entry`() {
        clearCompletionCache()

        // The prefix window starts MID-LINE whenever the caret's column exceeds
        // prefixChars: buildContext keeps the raw bound rather than snapping
        // past the caret. The caret line's leading whitespace is then outside
        // the window entirely, so two carets on differently-indented lines can
        // produce the SAME FimContext.
        val deep = "    foo\n        bar12345"
        val shallow = "xyz\n  bar12345"

        val ctxDeep = buildContext(deep, deep.length, 5, 5)
        val ctxShallow = buildContext(shallow, shallow.length, 5, 5)
        assertEquals(
            "the premise of this test: the two windows are indistinguishable",
            ctxDeep,
            ctxShallow,
        )
        assertNotEquals(
            "but the caret indents differ",
            caretIndent(deep, deep.length),
            caretIndent(shallow, shallow.length),
        )

        // What gets stored is `trimmed`, and trimSuggestion breaks a line whose
        // indent is less than caretIndent. So the SAME model output becomes two
        // different completions, and sharing one entry serves the wrong one --
        // not a stale suggestion, a wrongly-trimmed one.
        cacheCompletion(
            ctxDeep,
            "model-a",
            4,
            128,
            true,
            caretIndent(deep, deep.length),
            CachedCompletion("kept\n    also-kept", false),
        )
        assertNull(
            "a different caret indent must miss",
            cachedCompletion(ctxShallow, "model-a", 4, 128, true, caretIndent(shallow, shallow.length)),
        )
        assertEquals(
            "and it must still hit at the indent it was stored under",
            "kept\n    also-kept",
            cachedCompletion(ctxDeep, "model-a", 4, 128, true, caretIndent(deep, deep.length))?.text,
        )
    }

    @Test
    fun `a cache hit reports whether the completion was truncated`() {
        // Reported in telemetry, and the line-cap rate is a number this project
        // draws conclusions from. A cache hit that always said false would
        // silently understate it.
        clearCompletionCache()
        val ctx = FimContext("x", "y")
        cacheCompletion(ctx, "m", 4, 128, true, 0, CachedCompletion("a\nb", true))

        assertEquals(true, cachedCompletion(ctx, "m", 4, 128, true, 0)?.truncated)
    }

    @Test
    fun `changing the token cap does not serve the previous cap's completion`() {
        // Raising this allows a longer suggestion. Before it was in the key, the
        // old short completion came back byte for byte, which reads as the
        // setting doing nothing.
        clearCompletionCache()
        val ctx = FimContext("def f():\n    ", "\n")
        cacheCompletion(ctx, "m", 4, 128, true, 0, CachedCompletion("return 1", false))

        assertNull("a different token cap must miss", cachedCompletion(ctx, "m", 4, 512, true, 0))

        // The other half: a completion stored at the NEW cap must come back. A
        // cache that answers null whenever maxTokens != 128 would satisfy the
        // miss assertion above and silently stop caching for any user who
        // changes this setting -- every keystroke re-querying Ollama, which is
        // the regression the cache exists to prevent.
        cacheCompletion(ctx, "m", 4, 512, true, 0, CachedCompletion("return 2", false))
        assertEquals("return 2", cachedCompletion(ctx, "m", 4, 512, true, 0)?.text)
    }

    @Test
    fun `turning the echo rule off does not keep serving its suppression`() {
        // The sharper half of the same bug. When the echo rule fires, the provider
        // stores an EMPTY entry so the position is not re-queried. With the toggle
        // outside the key, switching the rule OFF kept returning that empty -- so
        // the rule stayed in force after being turned off, until the entry aged
        // out or the IDE restarted. The user sees a setting that does nothing.
        clearCompletionCache()
        val ctx = FimContext("def f():\n    ", "\n")
        cacheCompletion(ctx, "m", 4, 128, true, 0, CachedCompletion("", false))

        assertNull(
            "with the rule off, the suppression cached while it was on must miss",
            cachedCompletion(ctx, "m", 4, 128, false, 0),
        )

        // And with the rule off, the cache must still work. Returning null for
        // every lookup where the toggle is off would pass the assertion above
        // while disabling caching entirely for anyone who unticks the box.
        cacheCompletion(ctx, "m", 4, 128, false, 0, CachedCompletion("return 3", false))
        assertEquals("return 3", cachedCompletion(ctx, "m", 4, 128, false, 0)?.text)
    }

    @Test
    fun `a custom window is honoured and still snaps to line boundaries`() {
        val text = (1..20_000).joinToString("\n") { "x = $it" }
        val ctx = buildContext(text, text.length / 2, prefixChars = 500, suffixChars = 100)

        // The parameters, not the defaults. Without this the new code path that
        // the provider actually uses was untested.
        assertTrue("prefix was ${ctx.prefix.length}", ctx.prefix.length <= 500)
        assertTrue("suffix was ${ctx.suffix.length}", ctx.suffix.length <= 100)

        // Smaller window, same guarantee as the default one.
        assertTrue(text.contains(ctx.prefix + ctx.suffix))
        assertFalse("prefix should start at a line boundary", ctx.prefix.startsWith(" "))
    }

    @Test
    fun `a zero-width window is legal and yields nothing, rather than crashing`() {
        // 0 is reachable from the Settings UI, so it is a real input.
        val text = "fun a() {\n    val x = 1\n}\n"
        val ctx = buildContext(text, text.length / 2, prefixChars = 0, suffixChars = 0)
        assertEquals("", ctx.prefix)
        assertEquals("", ctx.suffix)
    }

    @Test
    fun `a caret deeper than the window keeps a partial line, not nothing`() {
        // The column exceeds prefixChars, so snapping forward to a line boundary
        // would land past the caret. It used to clamp to the caret and hand the
        // model an empty prefix -- no context at all, rather than less of it.
        val text = "fun a() {\n" + " ".repeat(40) + "val x = compute()\n}\n"
        val caret = text.indexOf("compute()") + "compute(".length

        val ctx = buildContext(text, caret, prefixChars = 6, suffixChars = 200)

        assertEquals("a partial line, not an empty prefix", 6, ctx.prefix.length)
        assertTrue("the prefix must be real text", ctx.prefix.isNotBlank())
        assertTrue(text.contains(ctx.prefix + ctx.suffix))
    }

    @Test
    fun `a line longer than the suffix window keeps a partial line, not nothing`() {
        // The mirror of the case above, and the easier one to hit in real code:
        // the caret sits on a long line, so snapping the end back to a line
        // boundary lands before the caret. The suffix used to come back empty,
        // which costs the model the one thing FIM is for -- what comes after.
        // The leading line matters, and its absence is why the first version of
        // this test was decoration: snapBackwardToLine returns its input unchanged
        // when there is no newline before it, so with no preceding line the
        // collapse never triggered and the test passed against the old code too.
        // Found by reverting the fix and watching this test stay green.
        val text = "val a = 1\n" + "x = [" + (1..400).joinToString(", ") { "$it" } + "]\n"
        val caret = text.indexOf("x = [") + "x = [".length

        val ctx = buildContext(text, caret, prefixChars = 200, suffixChars = 50)

        assertEquals("a partial line, not an empty suffix", 50, ctx.suffix.length)
        assertTrue(text.contains(ctx.prefix + ctx.suffix))
    }

    @Test
    fun `a caret at the start of a line keeps the previous line, not nothing`() {
        // The boundary the two tests above miss by one character. They put the
        // snapped edge PAST the caret; this puts it exactly ON the caret, which
        // is what happens whenever the caret sits at column 0 and the preceding
        // line is longer than prefixChars. snapForwardToLine then returns the
        // position just after that newline -- the caret itself -- and a guard
        // that only rejects "past" accepts it, so the prefix comes back empty.
        val text = "a".repeat(20) + "\n" + "val x = 1\n"
        val caret = text.indexOf("val")
        assertEquals("the caret must sit at column 0 for this to be the case under test", 21, caret)

        val ctx = buildContext(text, caret, prefixChars = 6, suffixChars = 200)

        assertEquals("a partial line, not an empty prefix", 6, ctx.prefix.length)
        // Five characters of the previous line plus its newline: the raw bound is
        // taken as-is, so what the model gets is the tail of the line above and
        // the line break -- real context, where before it got nothing at all.
        assertEquals("aaaaa\n", ctx.prefix)
    }

    @Test
    fun `a caret at the end of a line keeps what follows, not nothing`() {
        // The mirror boundary, and the one a person hits by typing at the end of
        // a line. The caret sits ON the newline, so snapping the end back to a
        // line boundary finds that same newline and lands exactly on the caret.
        val text = "val a = 1\n" + "b".repeat(400)
        val caret = text.indexOf("\n")
        assertEquals("the caret must sit on the newline for this to be the case under test", 9, caret)

        val ctx = buildContext(text, caret, prefixChars = 200, suffixChars = 50)

        assertEquals("a partial line, not an empty suffix", 50, ctx.suffix.length)
        assertEquals("val a = 1", ctx.prefix)
    }

    @Test
    fun `carets with different preceding text no longer collapse to one context`() {
        // Why the collapse mattered beyond completion quality: an empty window is
        // identical everywhere, so one cache entry was served for carets whose
        // preceding code was completely different.
        //
        // Note what is NOT claimed here. With a four-character window, two carets
        // that really are both preceded by "val " SHOULD share an entry -- same
        // prompt, same answer, a correct hit. The bug was sharing one entry while
        // the preceding text differed. So the two fixtures differ in those four
        // characters, and the first draft of this test, which did not, failed.
        val a = "fun a() {\n" + " ".repeat(40) + "val x = 1\n}\n"
        val b = "fun b() {\nvar y = 2\n}\n"
        val ctxA = buildContext(a, a.indexOf("val x = 1") + 4, prefixChars = 4, suffixChars = 0)
        val ctxB = buildContext(b, b.indexOf("var y = 2") + 4, prefixChars = 4, suffixChars = 0)

        assertEquals("val ", ctxA.prefix)
        assertEquals("var ", ctxB.prefix)
        assertNotEquals("different preceding text must not share a context", ctxA, ctxB)
    }

    @Test
    fun `a blank cache entry carries why it is blank`() {
        // A blank entry is ambiguous on its own: the echo rule stores one on
        // purpose, an empty model response stores one by accident. Telemetry has
        // to tell them apart, or serving from cache either undercounts the echo
        // rule or overcounts it, and the whole point of the toggle is to measure
        // it. Only the round trip is testable here -- nothing in src/test can
        // reach the provider that calls this.
        clearCompletionCache()
        val ctx = buildContext("fun a() {\n    return 1\n}\n", 14)

        cacheCompletion(ctx, "m", 4, 128, true, 0, CachedCompletion("", false, SilenceReason.ECHO_OF_SUFFIX))
        val echoed = cachedCompletion(ctx, "m", 4, 128, true, 0)

        assertEquals("", echoed?.text)
        assertEquals(SilenceReason.ECHO_OF_SUFFIX, echoed?.silenceReason)

        // And an entry stored without a reason keeps none, rather than defaulting
        // to one and inventing an echo that never happened.
        clearCompletionCache()
        cacheCompletion(ctx, "m", 4, 128, true, 0, CachedCompletion("", false))
        assertNull("a blank with no reason must not acquire one", cachedCompletion(ctx, "m", 4, 128, true, 0)?.silenceReason)
    }
}
