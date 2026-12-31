package dev.inlinefim

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.future.await
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Collections

// ---------------------------------------------------------------------------
// Context assembly
// ---------------------------------------------------------------------------
//
// What we send the model, and why.
//
// The naive options are "the whole file" and "the current line". Whole-file is
// wrong because prefill cost scales with prompt length: a 2000-line file would
// blow the latency budget on tokens the model does not need. Current-line is
// wrong because it strips the function signature and local variables the
// completion has to agree with.
//
// So: a character window around the caret, asymmetric. Code depends far more on
// what came before the caret than what comes after, so the prefix gets 3x the
// budget. Both edges snap to line boundaries, because handing a model half an
// identifier teaches it nothing except that the file is corrupt -- except where
// snapping would reach the caret or pass it, where a partial line is kept because
// context at all is worse. See buildContext.
//
// Starting values, not measured optima, and the two numbers with the most
// leverage over both latency and quality. Defaults for a setting, so they can be
// changed and felt without a rebuild.
//
// Note the limit honestly: the bench scripts cannot see the setting. They take
// these two numbers from bench/fim_window.py -- which is also the one Python
// port of buildContext, after two private copies of it drifted -- and
// bench/throughput.py keeps its own on purpose. So a measured sweep still means
// editing the Python as well, in two places rather than three, and making the
// bench read them from the command line is the real prerequisite for tuning
// this properly.

const val DEFAULT_PREFIX_CHARS = 3000
const val DEFAULT_SUFFIX_CHARS = 1000

/**
 * `data class` generates equals/hashCode/toString/copy from the constructor
 * properties -- roughly Python's @dataclass. The generated equals() is exactly
 * what makes this usable as a cache key below.
 */
data class FimContext(val prefix: String, val suffix: String)

/**
 * Default arguments, so the existing tests and any caller that does not care keep
 * working unchanged while the provider passes the user's configured values.
 */
fun buildContext(
    text: CharSequence,
    caret: Int,
    prefixChars: Int = DEFAULT_PREFIX_CHARS,
    suffixChars: Int = DEFAULT_SUFFIX_CHARS,
): FimContext {
    // Snap to whole lines, but never as far as the caret. Both edges used to clamp with
    // coerceAtMost/coerceAtLeast, which silently collapsed the window to EMPTY in
    // two reachable cases:
    //
    //   prefix: the caret's column is greater than prefixChars, so the next
    //           newline at or after (caret - prefixChars) lies beyond the caret.
    //   suffix: the caret sits on a line longer than suffixChars, so the last
    //           newline at or before (caret + suffixChars) lies before the caret.
    //
    // Either way the model got no context at all on that side rather than less of
    // it, which is both worse completions and, because the resulting FimContext is
    // ("", "") or similar, a context that is identical across unrelated carets and
    // files -- so one cache entry gets served everywhere.
    //
    // A partial line beats nothing: FIM models handle a prefix that begins
    // mid-token perfectly well, which is the whole point of the format. So when
    // snapping would reach or cross the caret, keep the raw bound. Landing exactly
    // ON the caret is the same disaster as landing past it -- an empty side -- and
    // it is the commoner case: it happens whenever the caret sits at column 0, or
    // at the end of a line, and that line is longer than the window.
    val rawStart = (caret - prefixChars).coerceAtLeast(0)
    val snappedStart = snapForwardToLine(text, rawStart)
    val start = if (snappedStart >= caret) rawStart else snappedStart

    val rawEnd = (caret + suffixChars).coerceAtMost(text.length)
    val snappedEnd = snapBackwardToLine(text, rawEnd)
    val end = if (snappedEnd <= caret) rawEnd else snappedEnd
    return FimContext(
        prefix = text.subSequence(start, caret).toString(),
        suffix = text.subSequence(caret, end).toString(),
    )
}

/**
 * Move [from] forward to the start of the next whole line. [buildContext] discards
 * this when it would reach or cross the caret, so the prefix it produces is NOT always
 * line-aligned -- the guarantee is this function's, not the context's.
 */
private fun snapForwardToLine(text: CharSequence, from: Int): Int {
    if (from <= 0) return 0
    val nl = text.indexOf('\n', from)
    return if (nl < 0) from else nl + 1
}

/**
 * Move [to] back to the end of the last whole line. As above, [buildContext]
 * discards this when it would reach or cross the caret.
 */
private fun snapBackwardToLine(text: CharSequence, to: Int): Int {
    if (to >= text.length) return text.length
    val nl = text.lastIndexOf('\n', to)
    return if (nl < 0) to else nl
}

// ---------------------------------------------------------------------------
// FIM prompt
// ---------------------------------------------------------------------------
//
// Qwen2.5-Coder's fill-in-the-middle format, PSM ordering. These are real tokens
// in the model's vocabulary, not text it reads -- which is exactly why this must
// go to Ollama with "raw": true. Without that flag Ollama wraps the string in a
// chat template and the special tokens get mangled into ordinary text.

fun fimPrompt(ctx: FimContext): String =
    "<|fim_prefix|>${ctx.prefix}<|fim_suffix|>${ctx.suffix}<|fim_middle|>"

/**
 * Anything that means "I am done filling the hole". Without these the base model
 * happily keeps generating the next function, the next file, forever.
 */
private val STOP_TOKENS = listOf(
    "<|endoftext|>", "<|fim_pad|>", "<|file_sep|>", "<|repo_name|>",
    "<|fim_prefix|>", "<|fim_suffix|>", "<|fim_middle|>",
    // <|cursor|> and the chat markers are also in Qwen2.5-Coder's vocabulary and
    // do leak out. bench/offline_eval.py caught this one in the wild:
    //   want: 'er {'   got: 'er() {<|cursor|>'
    // Without the stop it renders as literal garbage in the editor.
    "<|cursor|>", "<|im_start|>", "<|im_end|>",
)

// ---------------------------------------------------------------------------
// Cache
// ---------------------------------------------------------------------------
//
// Identical context must not re-query the model. This happens constantly in
// practice: undo, Esc-then-retype, arrow away and back, or the platform simply
// re-firing for a caret position we have already answered for.
//
// LinkedHashMap with accessOrder=true IS an LRU cache -- removeEldestEntry is
// the eviction hook. No cache library, no dependency.

private const val CACHE_ENTRIES = 256

/**
 * The context alone is NOT a sufficient key. A completion is a function of the
 * settings that produced it too: switch the model, or change the line cap, and
 * the right answer for the same caret position changes. Keying on context alone
 * meant changing either in Settings kept serving the old model's suggestions
 * until the entry aged out, which looks exactly like the setting not working.
 *
 * The invariant, stated once so the next person adding a setting can check it:
 * **every setting that can change what gets stored or shown belongs in this key.**
 * Two were missing for months, and both presented as the setting being ignored:
 *
 * - `maxTokens` bounds generation, so raising it should allow a longer
 *   suggestion. The old short one was served instead, byte for byte.
 * - `silenceEchoOfSuffix` makes the provider store an EMPTY entry when it
 *   suppresses an echo. With the toggle outside the key, turning it off kept
 *   returning that empty -- so the rule stayed in force after being switched
 *   off, until the entry aged out or the IDE restarted.
 *
 * `prefixChars` and `suffixChars` are deliberately absent: they change `ctx`
 * itself, which is already here. Where they do not change it -- a file shorter
 * than the window -- the context is genuinely identical and a hit is correct.
 */
private data class CacheKey(
    val ctx: FimContext,
    val model: String,
    val maxLines: Int,
    val maxTokens: Int,
    val silenceEchoOfSuffix: Boolean,
    /**
     * The indentation of the caret's own line, which is NOT derivable from
     * [ctx] and is not a setting -- which is how it stayed out of this key
     * until an adversarial review went looking one level further out.
     *
     * What gets stored is the TRIMMED completion, and `trimSuggestion` breaks
     * on the first fresh line indented less than the caret. Change the indent
     * and the same model output becomes a different completion.
     *
     * `ctx` does not imply it. `buildContext` keeps a MID-LINE prefix start
     * whenever snapping forward would reach or cross the caret, so once the
     * caret's column exceeds `prefixChars` the line's leading whitespace is
     * outside the window altogether. Proven, not argued:
     * `FimContextTest.equal context with a different caret indent must not
     * share an entry` builds two documents indented 8 and 2 that yield an
     * equal FimContext, and failed on this line before it existed.
     *
     * Not a staleness bug -- a wrongly-trimmed one. The user sees a suggestion
     * cut at someone else's indentation, or not cut where it should have been.
     */
    val caretIndent: Int,
)

/**
 * A cached result: the trimmed text, plus whether trimming actually cut anything.
 * The [truncated] flag has to live here -- telemetry reports it, and a cache hit
 * that reported `truncated = false` unconditionally would quietly understate how
 * often the line cap binds, a number this project draws conclusions from.
 *
 * [text] is blank when the request produced nothing worth showing, and
 * [silenceReason] says why, so that serving the entry from cache can replay the
 * same telemetry the live path recorded.
 *
 * Without it a blank entry is ambiguous: the echo rule stores one deliberately,
 * and an empty model response stores one incidentally. Attributing every blank
 * hit to the echo rule would overcount the one toggle this project most wants to
 * measure, which is worse than undercounting it.
 */
data class CachedCompletion(
    val text: String,
    val truncated: Boolean,
    val silenceReason: SilenceReason? = null,
    /**
     * Why [truncated] is set. Reported apart because the single flag was read
     * as the line cap alone while it also covered the dedent rule, and because
     * the cap's own detection was wrong -- see InlineFimProvider.
     *
     * These sit last so the positional callers above them keep their meaning.
     */
    val hitLineCap: Boolean = false,
    val trimmedByDedent: Boolean = false,
)

private val cache: MutableMap<CacheKey, CachedCompletion> = Collections.synchronizedMap(
    object : LinkedHashMap<CacheKey, CachedCompletion>(CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<CacheKey, CachedCompletion>): Boolean =
            size > CACHE_ENTRIES
    }
)

fun cachedCompletion(
    ctx: FimContext,
    model: String,
    maxLines: Int,
    maxTokens: Int,
    silenceEchoOfSuffix: Boolean,
    caretIndent: Int,
): CachedCompletion? =
    cache[CacheKey(ctx, model, maxLines, maxTokens, silenceEchoOfSuffix, caretIndent)]

fun cacheCompletion(
    ctx: FimContext,
    model: String,
    maxLines: Int,
    maxTokens: Int,
    silenceEchoOfSuffix: Boolean,
    caretIndent: Int,
    completion: CachedCompletion,
) {
    cache[CacheKey(ctx, model, maxLines, maxTokens, silenceEchoOfSuffix, caretIndent)] = completion
}

/** Test seam: the LRU is process-wide, so tests must be able to start from empty. */
fun clearCompletionCache() = cache.clear()

// ---------------------------------------------------------------------------
// Ollama client
// ---------------------------------------------------------------------------

const val DEFAULT_MODEL = "qwen2.5-coder:1.5b-base"
// 127.0.0.1, deliberately NOT localhost. On Windows `localhost` resolves to ::1
// first, Ollama binds IPv4 only, and every new connection eats ~2s failing over.
// Measured: 2428ms wall vs 101ms for an identical request. See bench/latency.py.
const val OLLAMA_URL = "http://127.0.0.1:11434/api/generate"

/**
 * Ollama answered, and said no.
 *
 * This used to be a silent `return`, which meant the commonest first-run failure
 * -- Ollama running but the model never pulled -- looked exactly like the plugin
 * having nothing to suggest. No grey text, no message, nothing in the log that
 * named the cause. The README grew a troubleshooting section to cover for it.
 *
 * Thrown rather than reported here on purpose: this file deliberately knows
 * nothing about the IDE, so the UI decision belongs to the provider. That also
 * keeps the engine testable against a plain HttpServer, with no platform running.
 */
class OllamaHttpException(
    val status: Int,
    val detail: String,
    val model: String,
) : RuntimeException("Ollama returned $status for model '$model': $detail")

/**
 * `object` is a singleton -- Kotlin's built-in equivalent of a module-level
 * instance. One HttpClient for the whole plugin; building one per request would
 * leak a thread pool every keystroke.
 */
object OllamaFim {

    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .build()

    /**
     * Streams the completion, one chunk per token.
     *
     * Streaming is what separates time-to-first-token from total time. With a
     * single blocking call the user waits for the last token before seeing the
     * first; here text appears as soon as the model produces it, which is the
     * number the latency budget is actually about.
     */
    fun stream(
        prompt: String,
        model: String = DEFAULT_MODEL,
        maxTokens: Int = 128,
        url: String = OLLAMA_URL,   // injectable so the cancellation test can point at a stub server
    ): Flow<String> = flow {
        val options = JsonObject().apply {
            addProperty("temperature", 0.2)   // near-greedy; autocomplete wants the likely token, not a creative one
            addProperty("num_predict", maxTokens)
            add("stop", JsonArray().apply { STOP_TOKENS.forEach { add(it) } })
        }
        val payload = JsonObject().apply {
            addProperty("model", model)
            addProperty("prompt", prompt)
            addProperty("raw", true)          // bypass the chat template -- see fimPrompt above
            addProperty("stream", true)
            addProperty("keep_alive", "30m")  // keeps weights resident; a cold load costs ~4.5s
            add("options", options)
        }

        val req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build()

        // ofInputStream() completes as soon as the response headers land, then
        // yields body bytes lazily as they arrive. That laziness is what gives us
        // a real first-token moment instead of one lump at the end.
        //
        // Deliberately NOT ofLines(), which is the obvious choice and hands you a
        // Stream<String> for free. Its stream is backed by a BufferedReader, and
        // BufferedReader synchronises close() on the same lock readLine() holds --
        // so closing it from another thread to abort a stalled read blocks behind
        // the very read it is trying to interrupt. Measured at 4987ms against a
        // 5000ms stall: it waits the whole thing out.
        //
        // The JDK's response InputStream is built for this instead: close() cancels
        // the subscription and pushes a sentinel so a blocked reader wakes up.
        val resp = http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream()).await()
        if (resp.statusCode() != 200) {
            // Ollama puts a readable reason in an "error" field; a 404 here is
            // almost always a model that was never pulled.
            //
            // A single read(), not readNBytes(2048): readNBytes bounds the size but
            // not the TIME -- it blocks until it has all 2048 bytes or hits EOF, and
            // the request timeout does not cover reading the body. A server that
            // answers non-200 and then holds the connection open would park this
            // thread indefinitely, with no cancellation path registered yet. One
            // read returns whatever has arrived, which for an error body is all of
            // it. Catching IOException rather than runCatching, so a
            // CancellationException could never be swallowed here.
            val raw = try {
                resp.body().use { body ->
                    val buf = ByteArray(2048)
                    val n = body.read(buf)
                    if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
                }
            } catch (e: IOException) {
                ""
            }

            // Fall back to the raw text, not to a placeholder. A reverse proxy or
            // the wrong port answering returns HTML, and "Bad Gateway" is far more
            // use to whoever is reading the balloon than "no readable error body".
            val detail = raw.trim().ifEmpty { "no readable error body" }.let { text ->
                runCatching { JsonParser.parseString(text).asJsonObject.get("error").asString }
                    .getOrDefault(text)
            }
            throw OllamaHttpException(resp.statusCode(), detail, model)
        }

        val body = resp.body()

        // hasNext() blocks on the socket between tokens, so a cancelled coroutine
        // would sit inside it until the next token arrived before reaching the
        // finally below. That used to be invisible at ~15ms per token, and this
        // comment used to say so.
        //
        // It stopped being invisible. Under a burst of typing, each keystroke
        // abandons a request and starts another; if the abandoned one keeps
        // generating, the new one queues behind it, which makes the next token
        // arrive later, which delays the next cancellation further. Ollama's log
        // caught the feedback loop as request durations climbing 2.4s -> 7.2s
        // across a single burst, all of them overlapping.
        //
        // invokeOnCompletion fires the instant the coroutine is cancelled, on
        // whatever thread cancelled it, so closing the body here unblocks the
        // read immediately instead of one token later.
        // Close the RAW stream, never the reader wrapped around it below -- that
        // is the whole point of the handler change above.
        // onCancelling = true is the entire fix. The default fires when the job
        // COMPLETES, and a cancelled job does not complete until the code inside
        // it unwinds -- which here means until the stalled read returns. The
        // handler would run right after the thing it was meant to interrupt.
        // onCancelling fires the moment cancellation begins instead.
        @OptIn(InternalCoroutinesApi::class)
        val closer = currentCoroutineContext().job.invokeOnCompletion(
            onCancelling = true,
            invokeImmediately = true,
        ) { runCatching { body.close() } }
        try {
            val reader = body.bufferedReader()
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val obj = JsonParser.parseString(line).asJsonObject
                obj.get("response")?.asString?.takeIf { it.isNotEmpty() }?.let { emit(it) }
                if (obj.get("done")?.asBoolean == true) break
            }
        } catch (e: Exception) {
            // Closing the body under a blocked read surfaces as an IO error rather
            // than a cancellation. If we were in fact cancelled, report that --
            // otherwise callers log a scary warning for something we did on purpose.
            currentCoroutineContext().ensureActive()
            throw e
        } finally {
            closer.dispose()
            // Still closed here for the ordinary paths: completion, and the
            // takeWhile in the provider aborting once it has enough lines.
            // CancellationTest fails if this line is removed -- verified, not assumed.
            runCatching { body.close() }
        }
    }.flowOn(Dispatchers.IO)
}
