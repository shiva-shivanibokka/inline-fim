package dev.inlinefim

import com.intellij.codeInsight.inline.completion.DebouncedInlineCompletionProvider
import com.intellij.codeInsight.inline.completion.InlineCompletionEvent
import com.intellij.codeInsight.inline.completion.InlineCompletionProviderID
import com.intellij.codeInsight.inline.completion.InlineCompletionRequest
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionGrayTextElement
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSingleSuggestion
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSuggestion
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.thisLogger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.takeWhile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Everything the provider needs to decide and to report, gathered in one read
 * action so the document cannot shift underneath us mid-decision.
 */
private class Decision(
    val ctx: FimContext,
    val silence: SilenceReason?,
    val caretIndent: Int,
    val language: String,
)

/**
 * Says a failure out loud, but only when it is a different failure from the last
 * one we mentioned.
 *
 * The de-duplication is the whole point. This runs on every keystroke, so a naive
 * notification would fire a balloon per character typed while Ollama is down --
 * which is how a plugin gets uninstalled rather than fixed. Keying on the message
 * means "model not pulled" is said once, and says itself again only after the
 * problem changes.
 */
private object FailureNotice {

    private val lastReported = AtomicReference<String?>(null)

    fun report(title: String, detail: String) {
        val key = "$title|$detail"
        if (lastReported.getAndSet(key) == key) return
        NotificationGroupManager.getInstance()
            .getNotificationGroup("Inline FIM")
            .createNotification(title, detail, NotificationType.WARNING)
            .notify(null)   // application-level: the cause is the daemon, not a project
    }

    /** A success means the next failure is news again. */
    fun clear() = lastReported.set(null)
}

/**
 * Extending [DebouncedInlineCompletionProvider] rather than writing a debouncer:
 * the platform explicitly does NOT debounce typing events and ships this base
 * class for exactly this purpose.
 */
class InlineFimProvider : DebouncedInlineCompletionProvider() {

    override val id = InlineCompletionProviderID("dev.inlinefim.InlineFimProvider")

    // Runs on the UI thread on every keystroke, so it stays trivial. The real
    // decision needs the document and the parse tree, which is off-thread work.
    override fun isEnabled(event: InlineCompletionEvent): Boolean = true

    override suspend fun getDebounceDelay(request: InlineCompletionRequest): Duration =
        FimSettings.get().debounceMs.milliseconds

    override suspend fun getSuggestionDebounced(request: InlineCompletionRequest): InlineCompletionSuggestion {
        // A snapshot, not the live object. Every settings read below this line is
        // then consistent for the whole request, however the user edits Settings
        // while it is in flight.
        val settings = FimSettings.get().snapshot()
        val caret = request.endOffset

        val decision = readAction {
            val text = request.document.immutableCharSequence
            Decision(
                ctx = buildContext(text, caret, settings.prefixChars, settings.suffixChars),
                silence = textSilenceReason(text, caret, settings)
                    ?: psiSilenceReason(request.file, caret, settings),
                caretIndent = caretIndent(text, caret),
                language = request.file.language.displayName,
            )
        }

        // Knowing when NOT to suggest. A tool that suggests constantly gets
        // switched off, so silence is a feature, not a failure to produce output.
        decision.silence?.let { reason ->
            Telemetry.silent(reason, decision.language)
            return InlineCompletionSuggestion.Empty
        }

        val ctx = decision.ctx

        // Named, not positional. The key now carries three consecutive Int
        // parameters -- maxLines, maxTokens, caretIndent -- so a swapped pair
        // compiles, type-checks, and makes the store and the lookup disagree:
        // either the cache never hits, or it hands back an entry computed under
        // a different cap. No test in this suite would catch it, because the
        // cache tests call these functions directly and never come through the
        // provider. Naming them is cheaper than detecting it.
        cachedCompletion(
            ctx = ctx,
            model = settings.model,
            maxLines = settings.maxLines,
            maxTokens = settings.maxTokens,
            silenceEchoOfSuffix = settings.silenceEchoOfSuffix,
            caretIndent = decision.caretIndent,
        )?.let { cached ->
            if (cached.text.isBlank()) {
                // Served from cache, so the live path never ran and never logged.
                // Without this the counts for whichever rule stored the entry are
                // a floor rather than a count, and they fall further the better
                // the cache works. A blank entry with no reason came from an empty
                // model response, which is not a silence and is not counted.
                cached.silenceReason?.let { Telemetry.silent(it, decision.language) }
                return InlineCompletionSuggestion.Empty
            }
            Telemetry.suggestionShown(
                SuggestionRecord(
                    model = settings.model,
                    language = decision.language,
                    prefixChars = ctx.prefix.length,
                    suffixChars = ctx.suffix.length,
                    suggestionChars = cached.text.length,
                    suggestionLines = cached.text.count { it == '\n' } + 1,
                    ttftMs = 0,
                    totalMs = 0,
                    cached = true,
                    truncated = cached.truncated,
                    hitLineCap = cached.hitLineCap,
                    trimmedByDedent = cached.trimmedByDedent,
                )
            )
            return InlineCompletionSingleSuggestion.build {
                emit(InlineCompletionGrayTextElement(cached.text))
            }
        }

        // Collect the whole completion before showing any of it.
        //
        // This is a deliberate reversal of Step 3, and it costs us the streaming
        // effect. The reason: trimming to a line budget and detecting an echo of
        // the suffix are both judgements about the WHOLE suggestion, and you
        // cannot un-show text you have already rendered. Showing a wall of code
        // and retracting it is worse than waiting 200ms more for a good one.
        //
        // Because nothing shows until the last token, the number the user feels
        // is total, not TTFT. The bench said p50 total 210ms and this comment
        // used to call that "inside the budget anyway". Real editing telemetry
        // said 1567ms, because the bench let the model stop early and real use
        // did not: 83% of suggestions hit the line cap. We were paying for 128
        // tokens and showing four lines of them.
        //
        // So stop reading as soon as no further token could change what is
        // displayed. takeWhile cancels the upstream flow, which closes the
        // response body, which aborts the request -- the model stops generating
        // rather than finishing into a buffer nobody reads.
        val started = System.nanoTime()
        var ttftMs = -1L
        val full = StringBuilder()
        var newlines = 0

        try {
            OllamaFim.stream(fimPrompt(ctx), settings.model, settings.maxTokens)
                // trimSuggestion keeps at most maxLines lines and may stop sooner
                // on a dedent, so maxLines newlines is a hard upper bound on what
                // could ever be shown. Everything after it is waste by construction.
                .takeWhile { newlines < settings.maxLines }
                .collect { chunk ->
                    if (ttftMs < 0) ttftMs = (System.nanoTime() - started) / 1_000_000
                    full.append(chunk)
                    newlines += chunk.count { it == '\n' }
                }
        } catch (e: CancellationException) {
            // You typed again and the platform cancelled us. Normal and healthy --
            // but it MUST be rethrown. Swallowing a CancellationException breaks
            // cancellation for everything upstream, and it is the single easiest
            // way to get coroutines wrong.
            throw e
        } catch (e: OllamaHttpException) {
            // Ollama is up and refused: nearly always a model that was never
            // pulled. This one is worth saying, because the user cannot guess it
            // and silence is indistinguishable from having nothing to suggest.
            FailureNotice.report(
                if (e.status == 404) "Inline FIM: model not found" else "Inline FIM: Ollama error ${e.status}",
                if (e.status == 404) "${e.detail}\n\nRun:  ollama pull ${e.model}" else e.detail,
            )
            thisLogger().warn("inline-fim: ${e.message}")
            return InlineCompletionSuggestion.Empty
        } catch (e: Exception) {
            // Ollama not running, connection refused, timeout. The balloon is
            // reported once per distinct cause; the warn below is NOT -- it still
            // writes a line with a stack trace per failed request, which while
            // Ollama is down is one per debounced keystroke. Only the user-facing
            // noise was fixed, not the log noise.
            FailureNotice.report(
                "Inline FIM: cannot reach Ollama",
                "${e.javaClass.simpleName}: ${e.message ?: "no detail"}\n\n" +
                    "Check that Ollama is running:  ollama list",
            )
            thisLogger().warn("inline-fim: completion failed", e)
            return InlineCompletionSuggestion.Empty
        }

        // Got a completion, so whatever was wrong no longer is: let the next
        // failure be reported afresh instead of being swallowed as a repeat.
        FailureNotice.clear()

        val totalMs = (System.nanoTime() - started) / 1_000_000
        val raw = full.toString().trimEnd()
        val trimmed = trimSuggestion(raw, decision.caretIndent, settings.maxLines)

        // Whether the LINE CAP bound is `newlines >= maxLines` -- the same
        // condition `takeWhile` above stops on -- not whether trimming removed
        // characters.
        //
        // It was `trimmed.length < raw.length`, which misses the cap whenever
        // the chunk carrying the maxLines-th newline ends AT that newline:
        // `trimEnd()` removes it, `raw` is already exactly maxLines lines,
        // `trimSuggestion` finds nothing to cut, and the flag came back false
        // although generation had been aborted by the cap. That is the normal
        // shape once a model streams a newline as its own token, so it became
        // the common case the moment the early stop was added -- and the
        // README's "hit the line cap" row draws its headline improvement from
        // exactly this field. 11 of 27 and 11 of 25 shown suggestions in the
        // two post-early-stop sessions sit at the cap with the flag clear.
        //
        // The two causes are reported separately because the column that
        // conflated them was read as the line cap alone.
        val hitLineCap = newlines >= settings.maxLines
        val trimmedByDedent = trimmed.length < raw.length && !hitLineCap
        val truncated = hitLineCap || trimmed.length < raw.length

        // The model can see the suffix, and sometimes decides the likeliest
        // continuation IS the suffix. Accepting that gives you the line twice.
        if (settings.silenceEchoOfSuffix && isEchoOfSuffix(trimmed, ctx.suffix)) {
            cacheCompletion(
                ctx = ctx,
                model = settings.model,
                maxLines = settings.maxLines,
                maxTokens = settings.maxTokens,
                silenceEchoOfSuffix = settings.silenceEchoOfSuffix,
                caretIndent = decision.caretIndent,
                completion = CachedCompletion("", false, silenceReason = SilenceReason.ECHO_OF_SUFFIX),
            )
            Telemetry.silent(SilenceReason.ECHO_OF_SUFFIX, decision.language)
            return InlineCompletionSuggestion.Empty
        }

        cacheCompletion(
            ctx = ctx,
            model = settings.model,
            maxLines = settings.maxLines,
            maxTokens = settings.maxTokens,
            silenceEchoOfSuffix = settings.silenceEchoOfSuffix,
            caretIndent = decision.caretIndent,
            completion = CachedCompletion(
                trimmed,
                hitLineCap = hitLineCap,
                trimmedByDedent = trimmedByDedent,
                truncated = truncated,
            ),
        )
        if (trimmed.isBlank()) return InlineCompletionSuggestion.Empty

        thisLogger().info(
            "inline-fim: ttft=${ttftMs}ms total=${totalMs}ms " +
                "prefix=${ctx.prefix.length}ch suffix=${ctx.suffix.length}ch " +
                "-> ${raw.length}ch trimmed=${trimmed.length}ch"
        )

        Telemetry.suggestionShown(
            SuggestionRecord(
                model = settings.model,
                language = decision.language,
                prefixChars = ctx.prefix.length,
                suffixChars = ctx.suffix.length,
                suggestionChars = trimmed.length,
                suggestionLines = trimmed.count { it == '\n' } + 1,
                ttftMs = ttftMs,
                totalMs = totalMs,
                cached = false,
                truncated = truncated,
                hitLineCap = hitLineCap,
                trimmedByDedent = trimmedByDedent,
            )
        )

        return InlineCompletionSingleSuggestion.build {
            emit(InlineCompletionGrayTextElement(trimmed))
        }
    }
}
