package dev.inlinefim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

/**
 * A request must see one consistent set of settings from start to finish. The
 * provider reads several fields more than once -- `silenceEchoOfSuffix` decides
 * the echo branch and then forms part of the cache key -- and `FimSettings.get()`
 * hands out the live object the Settings UI writes into.
 *
 * The reflective test is the point. A hand-written copy invites exactly one bug:
 * someone adds a field and does not add it to the copy. Listing the fields in the
 * test would repeat the mistake, so it walks them instead, and a new field fails
 * here until `snapshot()` carries it.
 */
class SettingsSnapshotTest {

    private fun populated() = FimSettings.State().also {
        it.model = "some-other-model"
        it.debounceMs = 321
        it.maxTokens = 512
        it.maxLines = 9
        it.prefixChars = 1234
        it.suffixChars = 567
        it.silenceMidWord = false
        it.silenceTrailingText = false
        it.silenceLineComplete = false
        it.silenceInComments = false
        it.silenceInStrings = false
        it.silenceEchoOfSuffix = false
        it.telemetryEnabled = false
    }

    @Test
    fun `the snapshot carries every declared field`() {
        val original = populated()
        val copy = original.snapshot()

        // Walked, not listed. Every field is deliberately set away from its
        // default in `populated()`, so a field the snapshot forgets comes back as
        // the default and fails here by name.
        val fields = FimSettings.State::class.java.declaredFields
            .filterNot { it.isSynthetic }
        assertEquals(
            "no fields found by reflection -- this test would pass vacuously",
            true,
            fields.isNotEmpty(),
        )
        for (f in fields) {
            f.isAccessible = true
            assertEquals("field ${f.name} was not carried into the snapshot", f.get(original), f.get(copy))
        }
    }

    @Test
    fun `the snapshot is a different object, so later edits do not reach it`() {
        val live = populated()
        val taken = live.snapshot()
        assertNotSame(live, taken)

        // The scenario: the user presses Apply while a request is in flight.
        live.silenceEchoOfSuffix = true
        live.maxTokens = 2048
        live.model = "changed-mid-request"

        assertEquals(false, taken.silenceEchoOfSuffix)
        assertEquals(512, taken.maxTokens)
        assertEquals("some-other-model", taken.model)
    }
}
