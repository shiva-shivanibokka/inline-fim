package dev.inlinefim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * What this plugin is allowed to REMEMBER, and what it must re-read every request.
 *
 * The cache is memory: a completion stored under one context is handed back for
 * the next keystroke that lands in the same place. Everything else -- the
 * document text, the caret, the PSI tree, and a settings snapshot -- is context,
 * read fresh each time. The bug this guards is a setting that changes what a
 * completion IS while not forming part of the key: the user changes it, and the
 * plugin keeps serving the answer it worked out under the old one. Nothing in
 * the editor looks wrong. The suggestion is simply stale -- and reachable only
 * where the cache is warm, which is a property of the code rather than
 * something `bench/sessions/` has ever shown.
 *
 * Two invariants keep that from happening, and this file asserts both:
 *
 *  1. Every field of [FimSettings.State] is either part of the cache key, or
 *     named below with the reason it cannot affect a stored completion.
 *  2. The silence gate runs BEFORE the cache is consulted, which is what makes
 *     half those reasons true. Reverse those two and turning a rule ON stops
 *     working wherever the cache is warm -- the plugin suggests in exactly the
 *     place the user just told it not to, which is the product's one promise.
 *
 * Both are checked by reading the source, which is blunt and worth saying out
 * loud. A behavioural test would need an `InlineCompletionRequest`, a document
 * and a PSI file, and the rest of this suite deliberately tests `Silence.kt` and
 * `buildContext` directly rather than standing up the platform. So this verifies
 * that the code is WRITTEN the way the reasons below claim, not that the
 * assembled plugin behaves that way. It would catch the edit that breaks the
 * invariant; it would not catch a platform change underneath it.
 *
 * The allowlist's shape is the point: an exemption is allowed, but it has to be
 * written down and carry a reason, so that the next person adding a setting
 * decides on purpose rather than by forgetting.
 */
class CacheKeyCoverageTest {

    /**
     * Settings that are deliberately NOT part of the cache key, with why.
     *
     * A reason here is a claim about the code, not a preference. If one stops
     * being true the entry must go, not the test.
     */
    private val notInTheKey = mapOf(
        "debounceMs" to
            "Delays the request. It cannot change the text the model returns, " +
            "so two requests that differ only in how long they waited are the " +
            "same request.",
        "prefixChars" to
            "Changes `ctx` itself, which IS in the key. Where it does not -- a " +
            "file shorter than the window -- the context really is identical " +
            "and a hit is correct.",
        "suffixChars" to
            "Same as prefixChars: it is an input to buildContext, not a " +
            "separate dimension on top of the context it produces.",
        "silenceMidWord" to
            "A gate evaluated against the editor state before the cache is " +
            "consulted; the request returns Empty and never reaches a lookup, " +
            "so no stored completion can depend on it. Invariant 2 below.",
        "silenceTrailingText" to "Pre-cache gate, as silenceMidWord.",
        "silenceLineComplete" to "Pre-cache gate, as silenceMidWord.",
        "silenceInComments" to "Pre-cache gate, as silenceMidWord (PSI side).",
        "silenceInStrings" to "Pre-cache gate, as silenceMidWord (PSI side).",
        "telemetryEnabled" to
            "Decides whether a record is written, never what the completion " +
            "says. A cached hit replays telemetry from the stored " +
            "silenceReason, which is in the stored value, not the key.",
    )

    private fun projectDir(): File {
        // Gradle runs tests with the project directory as the working directory,
        // but walking up to the marker survives a runner that does not.
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        fail("could not find the project root: no settings.gradle.kts above ${System.getProperty("user.dir")}")
        error("unreachable")
    }

    private fun source(relative: String): String {
        val file = File(projectDir(), relative)
        assertTrue("missing source file: $relative", file.isFile)
        return file.readText()
    }

    /**
     * Every `var` declared in FimSettings' `State` class, the persisted ones.
     *
     * Scoped to that class body on purpose. A looser pattern over the whole file
     * also matches `private var state = State()` further down, which is not a
     * setting; the first version of this helper excluded it only by accident,
     * because it demanded an explicit `: Type` that line happens to lack.
     *
     * The type annotation is optional here, and that is the point. `var enableFoo
     * = true` persists exactly like `var enableFoo: Boolean = true` -- the
     * platform serialises by reflection -- and it is the more idiomatic way to
     * write it. Requiring the colon meant a field added that way would not have
     * been reported as unaccounted; it would not have been seen at all, and this
     * test would have passed. The single failure mode it exists to catch.
     *
     * Modifiers and annotations are allowed for the same reason: `@OptionTag var
     * x: Int` is a persisted setting and `^\s*var` does not match it.
     */
    private fun settingsFields(): List<String> {
        val text = source("src/main/kotlin/dev/inlinefim/FimSettings.kt")

        val open = text.indexOf("class State {")
        assertTrue("could not find `class State {` in FimSettings.kt", open >= 0)
        var depth = 0
        var end = -1
        for (i in text.indexOf('{', open) until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) { end = i; break }
                }
            }
        }
        assertTrue("could not find the end of the State class body", end > open)
        val body = text.substring(open, end)

        val fields = Regex(
            """^[ \t]*(?:(?:@[A-Za-z][A-Za-z0-9]*(?:\([^)]*\))?|private|internal|public|protected|lateinit)[ \t]+)*""" +
                """var[ \t]+([A-Za-z_][A-Za-z0-9_]*)[ \t]*[:=]""",
            RegexOption.MULTILINE,
        ).findAll(body).map { it.groupValues[1] }.toList()

        assertTrue(
            "found only ${fields.size} settings fields -- the pattern has stopped " +
                "matching, which would make every assertion below vacuous. It is " +
                "a floor, not a count: it cannot notice three of thirteen going " +
                "missing, so keep the pattern honest as well.",
            fields.size >= 13,
        )
        return fields
    }

    /** The `val name: Type` lines of the private CacheKey data class. */
    private fun cacheKeyComponents(): List<String> {
        val text = source("src/main/kotlin/dev/inlinefim/FimEngine.kt")
        val block = Regex("""private data class CacheKey\(([^)]*)\)""", RegexOption.DOT_MATCHES_ALL)
            .find(text)
        if (block == null) {
            fail("could not find `private data class CacheKey(` in FimEngine.kt")
            error("unreachable")
        }
        val components = Regex("""val ([A-Za-z][A-Za-z0-9]*)\s*:""")
            .findAll(block.groupValues[1])
            .map { it.groupValues[1] }
            .toList()
        assertTrue("CacheKey parsed as empty", components.isNotEmpty())
        return components
    }

    @Test
    fun `every setting is either in the cache key or exempted with a reason`() {
        val inKey = cacheKeyComponents().toSet()
        val unaccounted = settingsFields().filter { it !in inKey && it !in notInTheKey }
        assertTrue(
            "These settings are neither part of the cache key nor listed in " +
                "notInTheKey: $unaccounted.\n\n" +
                "Decide which it is. If changing it can change the text a " +
                "completion contains, add it to CacheKey -- otherwise the " +
                "plugin will serve the answer it computed under the old value " +
                "to anyone whose cache is warm, and nothing will look broken. " +
                "If it cannot, add it to notInTheKey WITH the reason.",
            unaccounted.isEmpty(),
        )
    }

    @Test
    fun `the exemption list does not outlive the settings it exempts`() {
        val fields = settingsFields().toSet()
        val stale = notInTheKey.keys.filter { it !in fields }
        assertTrue(
            "notInTheKey names settings that no longer exist: $stale. A reason " +
                "for a field nobody has is a reason nobody reads.",
            stale.isEmpty(),
        )
    }

    @Test
    fun `no setting is both in the key and exempted from it`() {
        val inKey = cacheKeyComponents().toSet()
        val both = notInTheKey.keys.filter { it in inKey }
        assertTrue(
            "These are in CacheKey and also excused from it: $both. One of the " +
                "two is wrong, and the reason text says which was intended.",
            both.isEmpty(),
        )
    }

    /**
     * Per-request values that are NOT settings but DO change the stored text.
     *
     * This list exists because enumerating `FimSettings.State` was the wrong
     * frame, and an adversarial review found a live defect one level outside
     * it. `caretIndent` is computed from the document, belongs to no setting,
     * and decides where `trimSuggestion` breaks -- so it determines the value
     * that gets stored while being keyed by nothing. Two carets on lines
     * indented 8 and 2 produced an equal `FimContext` and shared one entry.
     * `FimContextTest` proves it behaviourally; this holds the key's shape.
     */
    private val perRequestInputsInTheKey = listOf("caretIndent")

    @Test
    fun `the key covers per-request inputs that are not settings`() {
        val inKey = cacheKeyComponents().toSet()
        val missing = perRequestInputsInTheKey.filter { it !in inKey }
        assertTrue(
            "These shape the stored completion but are absent from CacheKey: " +
                "$missing. A settings-only audit cannot see them, which is how " +
                "caretIndent stayed out of the key: what is cached is the " +
                "TRIMMED text, so anything the trim reads is part of the " +
                "identity of the thing being cached.",
            missing.isEmpty(),
        )
    }

    @Test
    fun `the provider passes the key's arguments by name`() {
        // The key carries three consecutive Int parameters (maxLines, maxTokens,
        // caretIndent). Positionally, a swapped pair compiles and type-checks,
        // and the store and the lookup then disagree. Nothing else in this suite
        // would notice: every cache test calls these functions directly rather
        // than through the provider, which CLAUDE.md says plainly.
        val text = source("src/main/kotlin/dev/inlinefim/InlineFimProvider.kt")
        val calls = Regex("""\b(cachedCompletion|cacheCompletion)\(([^;]*?)\n\s*\)""", RegexOption.DOT_MATCHES_ALL)
            .findAll(text)
            .toList()
        assertTrue(
            "found ${calls.size} multi-line cache calls in the provider; " +
                "expected 3 (one lookup, two stores). If a call moved or became " +
                "single-line this test stopped checking it.",
            calls.size == 3,
        )
        for (call in calls) {
            val args = call.groupValues[2]
            for (name in listOf("maxLines", "maxTokens", "caretIndent")) {
                assertTrue(
                    "${call.groupValues[1]} passes $name positionally. Name it: " +
                        "three adjacent Ints make a silent swap writable.\n$args",
                    args.contains("$name ="),
                )
            }
        }
    }

    @Test
    fun `the silence gate is consulted before the cache`() {
        // Invariant 2. This is what makes five of the reasons above true: a gate
        // that ran after a cache hit would be a gate the cache can skip.
        val text = source("src/main/kotlin/dev/inlinefim/InlineFimProvider.kt")

        val gate = text.indexOf("decision.silence?.let")
        assertTrue("could not find the silence early-return in InlineFimProvider", gate >= 0)

        val lookup = text.indexOf("cachedCompletion(")
        assertTrue("could not find the cache lookup in InlineFimProvider", lookup >= 0)

        assertTrue(
            "The cache is consulted at $lookup, before the silence gate at " +
                "$gate. In that order, turning a silence rule ON has no effect " +
                "wherever the cache is already warm: the plugin keeps " +
                "suggesting in the place the user just excluded, and only for " +
                "the people who had been working there. Knowing when not to " +
                "suggest is this plugin's whole job.",
            gate < lookup,
        )

        // The gate must also RETURN, not merely be read: a branch that records
        // the reason and falls through is the same bug with a log line.
        val between = text.substring(gate, lookup)
        assertTrue(
            "The silence branch does not return before the cache lookup. " +
                "Recording the reason and continuing leaves the gate decorative.",
            between.contains("return InlineCompletionSuggestion.Empty"),
        )
    }

    /**
     * `truncated` conflates hitting the line cap with being cut at a dedent,
     * which is why the README carries a "true range" row rather than a figure.
     * `hitLineCap` and `trimmedByDedent` were added to the record to settle it
     * -- and then nothing read them, here or in `bench/`, so the ambiguity
     * stayed in the README while the data to resolve it was written on every
     * request. `accept_rate.py` reads them now, and it reports them as a split
     * of the truncated records, which is only meaningful if they are mutually
     * exclusive.
     *
     * That exclusivity is one `&& !hitLineCap` in the provider. Nothing in
     * `src/test/` executes `doFill`, so this is asserted on the source rather
     * than on behaviour -- stated plainly, because a source assertion proves
     * the line is written, not that it runs.
     */
    @Test
    fun `the two truncation reasons stay mutually exclusive`() {
        val text = source("src/main/kotlin/dev/inlinefim/InlineFimProvider.kt")

        val cap = Regex("""val hitLineCap = (.+)""").find(text)
        assertTrue("hitLineCap is no longer derived in the provider", cap != null)

        // Compare the WHOLE expression against the one expression that is
        // correct, on whitespace-normalised source. The first version of this
        // assertion only asked whether the line contained the literal
        // "!hitLineCap", which is a substring check wearing a semantic check's
        // error message: changing the derivation to
        //     (trimmed.length < raw.length && !hitLineCap) || hitLineCap
        // destroys exclusivity outright and still passes, because the literal
        // survives. Reformatting the same expression across two lines, which
        // changes nothing, made it fail. Exactly backwards, in both directions.
        //
        // Normalising first is what lets the check be exact without being
        // brittle: a reformat collapses to the same string, and any change to
        // what is actually computed does not.
        val flat = text.replace(Regex("""\s+"""), " ")
        val dedent = Regex("""val trimmedByDedent = ([^\n]*?)(?: val | if | return |\})""")
            .find(flat)
        assertTrue("trimmedByDedent is no longer derived in the provider", dedent != null)

        assertEquals(
            "trimmedByDedent's derivation changed. accept_rate.py reports the " +
                "two reasons as a split of the truncated records; if both can " +
                "be true at once that split double-counts, and if neither can " +
                "it accounts for nothing. Either way the README's 'true range' " +
                "row can never honestly be replaced by a figure. If this change " +
                "is deliberate, update accept_rate.py's split and this string " +
                "together -- not this string alone.",
            "trimmed.length < raw.length && !hitLineCap",
            dedent!!.groupValues[1].trim(),
        )

        // And both have to reach the record, or the split is of nothing.
        for (field in listOf("hitLineCap", "trimmedByDedent")) {
            assertTrue(
                "$field is computed and never written to telemetry",
                Regex("""$field = $field""").containsMatchIn(text),
            )
        }
    }

    /**
     * The reader and the writer have to agree on the key, or the split is
     * unreachable and says so in the words of a capture that predates it.
     *
     * This is the defect that sat in the repo for one commit: `Telemetry.kt`
     * writes `hit_line_cap`, matching every other key in the JSONL, and
     * `accept_rate.py` read `hitLineCap`, matching the Kotlin field. Neither
     * file was wrong on its own. The test above passed, because both fields
     * reach telemetry. The script ran clean, because a missing key is exactly
     * what a pre-fields capture looks like. Nothing was red.
     *
     * So: take the JSON names out of the Kotlin and require the Python to read
     * those, spelled the same way. A rename on either side now fails here.
     */
    @Test
    fun `the bench script reads the telemetry keys as telemetry writes them`() {
        val telemetry = source("src/main/kotlin/dev/inlinefim/Telemetry.kt")
        val script = source("bench/accept_rate.py")

        for (field in listOf("hitLineCap", "trimmedByDedent")) {
            val written = Regex("""addProperty\("([a-z_]+)", record\.$field\)""")
                .find(telemetry)
            assertTrue(
                "$field is no longer written to telemetry by addProperty, so " +
                    "this test cannot tell what name the script should read.",
                written != null,
            )
            val key = written!!.groupValues[1]
            assertTrue(
                "Telemetry.kt writes record.$field as \"$key\", and " +
                    "bench/accept_rate.py never mentions \"$key\". The script " +
                    "reads some other spelling, so its cap-vs-dedent split can " +
                    "never fire -- and it will report \"not recorded\", which " +
                    "is indistinguishable from having nothing to report.",
                script.contains("\"$key\""),
            )
        }
    }
}
