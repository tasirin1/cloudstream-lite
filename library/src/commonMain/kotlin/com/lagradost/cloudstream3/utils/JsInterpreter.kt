package com.lagradost.cloudstream3.utils

import androidx.annotation.VisibleForTesting
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.StringUtils.decodeUrl
import com.lagradost.cloudstream3.utils.StringUtils.encodeUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.math.E
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.truncate
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Lightweight pure-Kotlin JavaScript interpreter designed to replace Rhino for
 * our own deobfuscation use-cases.
 *
 * Supports the subset of JS that appears in obfuscated video-hosting scripts:
 *  - Variable declarations (var / let / const)
 *  - String, number (including hex `0x..` and legacy octal `0..`) and boolean literals
 *  - Arithmetic / bitwise / comparison / logical operators
 *  - String concatenation with +
 *  - String methods: split, join, reverse, replace, charAt, charCodeAt,
 *                    fromCharCode, substr, substring, slice, indexOf,
 *                    trim, toLowerCase, toUpperCase, toString, length
 *  - Array literals and methods: join, reverse, split, push, pop,
 *                                map, filter, forEach, length
 *  - parseInt / parseFloat / isNaN / isFinite
 *  - Math.*  (sin, cos, floor, ceil, round, abs, pow, sqrt, log, max, min, random)
 *  - String.fromCharCode
 *  - Ternary operator (a ? b : c)
 *  - if / else / while / for statements
 *  - Function declarations and calls (named and anonymous)
 *  - return / break / continue
 *  - Template literals (back-tick strings)
 *  - instanceof
 *  - typeof
 *
 * Every evaluation is bounded by an execution budget (wall-clock time and/or instruction
 * count, see [JS_DEFAULT_MAX_EXECUTION_TIME] / [JS_DEFAULT_MAX_INSTRUCTIONS]) so that
 * untrusted/obfuscated scripts containing an infinite loop (such as `while(true){}`)
 * cannot hang the calling thread forever. Note that since evaluation is synchronous, wrapping a call
 * in `withTimeout` will not pre-empt it mid-flight (there's no suspension point for the
 * coroutine machinery to act on) so the budget below is what actually guarantees the call
 * returns.
 *
 * Usage:
 *   val result = evalJs("var x = 1+2; x")
 *   // result == 3.0 (numbers are always Double internally)
 *
 *   // Drop-in replacement for the old Rhino-based evaluateString pattern:
 *   val ctx = JsContext()
 *   ctx.eval("var url = 'https:' + computeSuffix()")
 *   val url = ctx["url"]   // retrieves the variable as a String
 *
 *   // Or simpler:
 *   val url = evalJs("var url = 'https:' + computeSuffix()", "url")
 */

/** Default wall-clock budget for a single [evalJs] / [JsContext.eval] call before it's aborted. */
private val JS_DEFAULT_MAX_EXECUTION_TIME: Duration = 5.seconds

/** Hard backstop on statements/expressions executed, independent of wall-clock time. */
private const val JS_DEFAULT_MAX_INSTRUCTIONS: Long = 50_000_000L

/**
 * Audit-13 #12: cap for a SINGLE native allocation whose size a
 * script controls (Array(n), String.repeat, padStart/padEnd).
 * The execution budget is only checked between statements, so
 * without this a single expression like Array(1e9) or
 * "x".repeat(2_000_000_000) attempts a multi-GB allocation on
 * the device heap before any budget check can fire.
 *
 * Audit-25 #4: the cap applies to the RESULT of an operation,
 * not only to a literal/input size — `s += s` or
 * `a = a.concat(a)` in a loop doubles the allocation every
 * iteration while spending almost no instruction budget, so
 * every string/list-building operation below checks its
 * result size before allocating it.
 */
private const val JS_MAX_NATIVE_SIZE: Int = 1_000_000

// Audit-27 #1: recursion depth caps. The parser, the
// expression evaluator and JS function calls all recurse
// on script-controlled structure (nested parentheses,
// unary chains, flat left-deep operator chains, recursive
// functions, nested eval), and none of them was bounded:
// a hostile script overflowed the thread stack, and
// StackOverflowError escaped eval/loadExtractor as a crash
// instead of an empty result. The caps sit far above real
// deobfuscation scripts and far below a thread stack.
private const val JS_MAX_PARSE_DEPTH: Int = 400
private const val JS_MAX_CALL_DEPTH: Int = 256
private const val JS_MAX_EVAL_EXPR_DEPTH: Int = 512
private const val JS_MAX_STRINGIFY_DEPTH: Int = 128

// Audit-27 #2: cumulative allocation budget per top-level
// eval. The single-result cap above does not stop a loop
// retaining many individually-legal allocations —
// `while (true) a.push("x".repeat(10000))` keeps every
// string alive in `a` and grows the heap until OOM, while
// each repeat/push passes its own check and the instruction
// budget (50M) is far too coarse to trip first. Every
// allocation site now also charges its result (or, for
// incremental growth, its increment) against this total.
// 32M units is far above a real deobfuscation script's
// total churn.
//
// Audit-28 (Sedang): the counter used to be one
// process-wide var reset by every top-level eval, so
// concurrent evals reset each other's budget mid-flight
// (a hostile script could retain multiples of the cap
// whenever another extractor evaluated JS) and the
// non-atomic += lost charges under contention. Eval is
// synchronous on the calling thread, so the counter is
// thread-local: [total, depth]. Depth 0 means host code
// outside any eval, which is not charged. A re-entrant
// host eval on the same thread save/restores the outer
// total; nested JS eval() shares the outer budget.
private const val JS_MAX_CUMULATIVE_ALLOCATION: Long = 32_000_000L

private val jsAllocationState =
    object : ThreadLocal<LongArray>() {
        override fun initialValue(): LongArray = longArrayOf(0L, 0L)
    }

private fun chargeJsAllocation(units: Long) {
    if (units <= 0) return
    val state = jsAllocationState.get() ?: return
    if (state[1] == 0L) return
    state[0] += units
    if (state[0] > JS_MAX_CUMULATIVE_ALLOCATION) {
        throw JsExecutionLimitExceeded(
            "cumulative JS allocation exceeds $JS_MAX_CUMULATIVE_ALLOCATION"
        )
    }
}

private fun checkJsNativeSize(
    size: Long,
    what: String,
    charge: Long = size,
) {
    if (size > JS_MAX_NATIVE_SIZE) {
        throw JsExecutionLimitExceeded(
            "$what result exceeds max native size of $JS_MAX_NATIVE_SIZE"
        )
    }
    chargeJsAllocation(charge)
}

// Audit-26 #83: a legitimately large string (a packed
// payload literal over the cap, already allocated by the
// caller) must keep working for same-size operations and
// small appends; what the cap exists to stop is growth
// multiplication (s += s doubling). Allow results up to
// the cap, or barely above the largest input.
private fun checkJsGrowth(
    result: Long,
    largestInput: Long,
    what: String,
    secondLargestInput: Long = 0L,
) {
    if (result > JS_MAX_NATIVE_SIZE &&
        result > largestInput + 1024
    ) {
        throw JsExecutionLimitExceeded(
            "$what result exceeds max native size of $JS_MAX_NATIVE_SIZE"
        )
    }
    // Audit-27 #2: charge only the growth beyond the
    // largest input, so appending small pieces to a legit
    // large string charges the pieces, not the whole
    // string again per append.
    // Audit-28 #5: that undercharged big+big copies —
    // `a.push(s + s)` retained a fresh 2|s| string per
    // iteration while charging only |s|, and join/concat
    // of two large strings likewise. When the second
    // input is itself large, the result is a genuine
    // full copy: charge all of it. The remaining
    // big+small retained-copy shape (`a.push(s + "x")`)
    // is charged at the push site below.
    chargeJsAllocation(
        if (secondLargestInput > 1024) result
        else result - largestInput
    )
}

// Audit-28 #5: string payload retained by storing values
// into a list. Pushing the same string reference many
// times overcharges (only references are retained), but
// pushing fresh copies (`a.push(s + "x")` in a loop) was
// previously charged 1 unit per retained megabyte.
private fun jsStringPayload(values: Iterable<Any?>): Long {
    var total = 0L
    for (value in values) {
        if (value is String) total += value.length
    }
    return total
}

private fun cappedConcat(a: String, b: String): String {
    checkJsGrowth(
        a.length.toLong() + b.length,
        maxOf(a.length, b.length).toLong(), "string concat",
        minOf(a.length, b.length).toLong(),
    )
    return a + b
}

private fun cappedJoin(parts: List<String>, separator: String): String {
    var total = if (parts.size > 1) separator.length.toLong() * (parts.size - 1) else 0L
    var largest = 0L
    var secondLargest = 0L
    for (part in parts) {
        total += part.length
        if (part.length > largest) {
            secondLargest = largest
            largest = part.length.toLong()
        } else if (part.length > secondLargest) {
            secondLargest = part.length.toLong()
        }
    }
    checkJsGrowth(total, largest, "string join", secondLargest)
    return parts.joinToString(separator)
}

/**
 * Convert any JS runtime value to its JavaScript string representation.
 * Mirrors what JS `String(value)` would produce.
 */
fun jsValueToString(v: Any?): String = toJsString(v)

/**
 * Stateful JS execution context. Keeps variables alive between [eval] calls,
 * mimicking the Rhino "scope" object that extensions used to hold on to.
 *
 * Instances are created via [newJsContext], not by calling this constructor directly.
 *
 * @param maxExecutionTime wall-clock budget given to each [eval] call. Can still be
 *        changed after construction (e.g. from within [newJsContext]'s initializer
 *        block) as long as it's set before the first [eval]/[get]/[set] call, since the
 *        underlying interpreter is built lazily from whatever values these hold at that
 *        point. Changes made afterward have no effect.
 * @param maxInstructions hard cap on statements/expressions executed per [eval] call,
 *        independent of wall-clock time. Same lazy-initialization caveat as
 *        [maxExecutionTime] applies.
 * @param scope the [CoroutineScope] this context's cancellation is tied to. Supplied
 *        automatically by [newJsContext] from the caller's own coroutine context.
 */
class JsContext internal constructor(
    var maxExecutionTime: Duration = JS_DEFAULT_MAX_EXECUTION_TIME,
    var maxInstructions: Long = JS_DEFAULT_MAX_INSTRUCTIONS,
    private val scope: CoroutineScope,
) {
    /**
     * Built lazily so that any changes made to [maxExecutionTime]/[maxInstructions] inside
     * [newJsContext]'s initializer block (before the first [eval]/[get]/[set] call) are
     * still in effect when JsInterpreter is actually constructed. Once this has been
     * accessed once, further changes to the two vars above have no effect.
     */
    private val interpreter: JsInterpreter by lazy {
        JsInterpreter(maxExecutionTime, maxInstructions, scope)
    }

    /**
     * Evaluate [code] in this context. Returns the last expression value.
     *
     * @throws CancellationException if this context's underlying coroutine scope
     *         has been cancelled, e.g. by an enclosing `withTimeout`.
     */
    @Throws(CancellationException::class)
    suspend fun eval(code: String): Any? = interpreter.eval(code)

    /**
     * Retrieve a variable set by previously evaluated code, or via [set].
     * Returns `null` if never set.
     */
    operator fun get(name: String): Any? = interpreter.getVar(name)

    /** Expose a Kotlin value to subsequently evaluated JS code under the name [name]. */
    operator fun set(name: String, value: Any?) = interpreter.setVar(name, value)
}

/**
 * Creates a new [JsContext], running [initializer] on it before returning.
 *
 * The context's cancellation is automatically tied to whichever coroutine calls this
 * function. If that coroutine is later cancelled (e.g. an enclosing `withTimeout`
 * expires), any in-flight or subsequent [JsContext.eval] call on the returned
 * context will throw [CancellationException].
 *
 * [JsContext.maxExecutionTime] / [JsContext.maxInstructions] can be changed from
 * within [initializer] (via `this.maxExecutionTime = ...`) and will take effect, since
 * the underlying interpreter isn't built until the context is first used.
 *
 * Usage:
 *   val ctx = newJsContext {
 *       maxInstructions = 10_000
 *       set("x", 1.0)
 *       eval("x + 1")
 *   }
 */
suspend fun newJsContext(
    initializer: suspend JsContext.() -> Unit = {},
): JsContext {
    val scope = CoroutineScope(currentCoroutineContext())
    return JsContext(scope = scope).apply { initializer() }
}

/**
 * Evaluate [js] and return its last value, or the value of [variable] if specified.
 * Convenience wrapper for one-shot evaluations, equivalent to the old
 * `rhino.evaluateString(scope, js, ...)`.
 *
 * Cancellation is automatically tied to whichever coroutine calls this function. If
 * that coroutine is cancelled (e.g. an enclosing `withTimeout` expires), this call
 * throws [CancellationException].
 *
 * @param js The JavaScript code to evaluate.
 * @param variable Optional variable name to retrieve from the scope after evaluation.
 * @param maxExecutionTime wall-clock budget before the script is forcibly aborted.
 *        Defaults to [JS_DEFAULT_MAX_EXECUTION_TIME]; pass a smaller value for time-sensitive
 *        call sites (e.g. inside a `withTimeout`, which cannot itself interrupt this call).
 * @param maxInstructions hard cap on statements/expressions executed, independent of
 *        wall-clock time. Defaults to [JS_DEFAULT_MAX_INSTRUCTIONS].
 * @return The last expression value, or the named variable value if [variable] is specified.
 *         Returns [Unit] on evaluation failure, timeout, or when the result is JS undefined.
 *         JS null is represented as Kotlin null. Use [jsValueToString] to convert to a JS string.
 */
@Throws(CancellationException::class)
suspend fun evalJs(
    js: String,
    variable: String? = null,
    maxExecutionTime: Duration = JS_DEFAULT_MAX_EXECUTION_TIME,
    maxInstructions: Long = JS_DEFAULT_MAX_INSTRUCTIONS,
): Any? {
    val scope = CoroutineScope(currentCoroutineContext())
    return evalJsInternal(js, variable, maxExecutionTime, maxInstructions, scope)
}

@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
internal fun evalJsInternal(
    js: String,
    variable: String? = null,
    maxExecutionTime: Duration = JS_DEFAULT_MAX_EXECUTION_TIME,
    maxInstructions: Long = JS_DEFAULT_MAX_INSTRUCTIONS,
    scope: CoroutineScope? = null,
): Any? {
    val interpreter = JsInterpreter(maxExecutionTime, maxInstructions, scope)
    val result = interpreter.eval(js)
    return if (variable != null) interpreter.getVar(variable) else result
}

private enum class TT {
    NUMBER, STRING, TEMPLATE, IDENT, PLUS, MINUS, STAR, SLASH, PERCENT, POW, EQ, EQEQ, EQEQEQ,
    NEQ, NEQEQ, LT, LTEQ, GT, GTEQ, AND, OR, NOT, AMP, PIPE, CARET, TILDE,
    LSHIFT, RSHIFT, URSHIFT, PLUSEQ, MINUSEQ, STAREQ, SLASHEQ, PERCENTEQ, POWEQ,
    ANDEQ, OREQ, CARETEQ, LSHIFTEQ, RSHIFTEQ, URSHIFTEQ, QQEQ, ANDANDEQ, OROREQ,
    PLUSPLUS, MINUSMINUS, DOT, COMMA, SEMI, COLON, QUESTION, QQ, QDOT, LPAREN, RPAREN,
    LBRACE, RBRACE, LBRACKET, RBRACKET, SPREAD, ARROW, EOF
}

private data class Token(val type: TT, val raw: String, val pos: Int)

private class Lexer(private val src: String) {
    var pos = 0
    private val tokens = mutableListOf<Token>()
    private var idx = 0

    init { tokenize() }

    private fun tokenize() {
        while (pos < src.length) {
            skipWhitespaceAndComments()
            if (pos >= src.length) break
            val c = src[pos]
            when {
                c.isDigit() || (c == '.' && pos + 1 < src.length && src[pos + 1].isDigit()) -> readNumber()
                c == '"' || c == '\'' || c == '`' -> readString(c)
                c.isLetter() || c == '_' || c == '$' -> readIdent()
                else -> readOp()
            }
        }
        tokens.add(Token(TT.EOF, "", pos))
    }

    private fun skipWhitespaceAndComments() {
        while (pos < src.length) {
            val c = src[pos]
            if (c.isWhitespace()) { pos++; continue }
            if (c == '/' && pos + 1 < src.length) {
                when (src[pos + 1]) {
                    '/' -> { pos = src.indexOf('\n', pos).let { if (it < 0) src.length else it + 1 }; continue }
                    '*' -> {
                        val end = src.indexOf("*/", pos + 2)
                        pos = if (end < 0) src.length else end + 2; continue
                    }
                    else -> {}
                }
            }
            break
        }
    }

    private fun readNumber() {
        val start = pos
        if (pos + 1 < src.length && src[pos] == '0' &&
            (src[pos + 1] == 'x' || src[pos + 1] == 'X')
        ) {
            pos += 2
            while (pos < src.length && src[pos].isLetterOrDigit()) pos++
        } else {
            while (pos < src.length && (src[pos].isDigit() || src[pos] == '.')) pos++
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos].isDigit()) pos++
            }
        }
        tokens.add(Token(TT.NUMBER, src.substring(start, pos), start))
    }

    private fun readString(quote: Char) {
        val start = pos++
        val sb = StringBuilder()
        if (quote == '`') {
            readTemplate(start)
            return
        } else {
            while (pos < src.length && src[pos] != quote) {
                if (src[pos] == '\\') appendEscape(sb)
                else sb.append(src[pos++])
            }
            if (pos < src.length) pos++
        }
        tokens.add(Token(TT.STRING, sb.toString(), start))
    }

    // Audit-18 #4: \xHH and \uHHHH were never decoded —
    // unescape() only maps single letters, so "\x68\x74"
    // came out as "x68x74" instead of "ht". Hex/unicode
    // escapes are a standard deobfuscation idiom.
    private fun appendEscape(sb: StringBuilder) {
        // src[pos] is the backslash
        if (pos + 1 >= src.length) {
            sb.append('\\'); pos++; return
        }
        when (val c = src[pos + 1]) {
            'x' -> {
                val hex = src.substring(pos + 2, minOf(pos + 4, src.length))
                val v = if (hex.length == 2) hex.toIntOrNull(16) else null
                if (v != null) { sb.append(v.toChar()); pos += 4 }
                else { sb.append('x'); pos += 2 }
            }
            'u' -> {
                val hex = src.substring(pos + 2, minOf(pos + 6, src.length))
                val v = if (hex.length == 4) hex.toIntOrNull(16) else null
                if (v != null) { sb.append(v.toChar()); pos += 6 }
                else { sb.append('u'); pos += 2 }
            }
            '0' -> { sb.append('\u0000'); pos += 2 }
            else -> { sb.append(unescape(c)); pos += 2 }
        }
    }

    // Audit-19 #5: template literals now interpolate
    // ${...}. Literal parts are escape-decoded as before;
    // each expression's source is carried in the token
    // between U+0001/U+0002 markers for the parser to
    // sub-parse (those control chars cannot appear in
    // real script source unescaped).
    private fun readTemplate(start: Int) {
        val sb = StringBuilder()
        while (pos < src.length && src[pos] != '`') {
            when {
                src[pos] == '\\' -> {
                    // Audit-20 #8: an escape can itself decode
                    // TO a marker char (`\u0001` in a literal
                    // part) — double any marker the escape
                    // produced so parseTemplate keeps it as
                    // literal text instead of misparsing the
                    // rest as an expression.
                    val tmp = StringBuilder()
                    appendEscape(tmp)
                    for (ch in tmp) {
                        if (ch == '\u0001' || ch == '\u0002') sb.append(ch)
                        sb.append(ch)
                    }
                }
                src[pos] == '$' && pos + 1 < src.length && src[pos + 1] == '{' -> {
                    val close = findCloseBrace(pos + 2)
                    sb.append('\u0001')
                    sb.append(src.substring(pos + 2, close))
                    sb.append('\u0002')
                    pos = if (close < src.length) close + 1 else src.length
                }
                else -> sb.append(src[pos++])
            }
        }
        if (pos < src.length) pos++ // consume closing `
        tokens.add(Token(TT.TEMPLATE, sb.toString(), start))
    }

    private fun findCloseBrace(from: Int): Int {
        var depth = 1
        var i = from
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
                '"', '\'' -> i = skipQuoted(i)
                '`' -> i = skipTemplateEnd(i)
                '\\' -> i++
            }
            i++
        }
        return src.length
    }

    private fun skipQuoted(i: Int): Int {
        val q = src[i]
        var j = i + 1
        while (j < src.length) {
            if (src[j] == '\\') {
                j += 2
                continue
            }
            if (src[j] == q) return j
            j++
        }
        return src.length
    }

    private fun skipTemplateEnd(i: Int): Int {
        var j = i + 1
        while (j < src.length) {
            when (src[j]) {
                '\\' -> j++
                '`' -> return j
                '$' -> if (j + 1 < src.length && src[j + 1] == '{') j = findCloseBrace(j + 2)
            }
            j++
        }
        return src.length
    }

    private fun unescape(c: Char): Char = when (c) {
        'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; 'b' -> '\b'
        '\'' -> '\''; '"' -> '"'; '\\' -> '\\'; '`' -> '`'
        else -> c
    }

    private fun readIdent() {
        val start = pos
        while (pos < src.length && (src[pos].isLetterOrDigit() || src[pos] == '_' || src[pos] == '$')) pos++
        tokens.add(Token(TT.IDENT, src.substring(start, pos), start))
    }

    private fun readOp() {
        val start = pos
        val c = src[pos++]
        val next = if (pos < src.length) src[pos] else '\u0000'
        val nn = if (pos + 1 < src.length) src[pos + 1] else '\u0000'
        fun adv(t: TT, n: Int = 0): Token { pos += n; return Token(t, "", start) }
        val tok = when (c) {
            '+' -> when (next) { '+' -> adv(TT.PLUSPLUS, 1); '=' -> adv(TT.PLUSEQ, 1); else -> Token(TT.PLUS, "+", start) }
            '-' -> when (next) { '-' -> adv(TT.MINUSMINUS, 1); '=' -> adv(TT.MINUSEQ, 1); else -> Token(TT.MINUS, "-", start) }
            '*' -> when {
                next == '*' && nn == '=' -> adv(TT.POWEQ, 2)
                next == '*' -> adv(TT.POW, 1)
                next == '=' -> adv(TT.STAREQ, 1)
                else -> Token(TT.STAR, "*", start)
            }
            '/' -> if (next == '=') adv(TT.SLASHEQ, 1) else Token(TT.SLASH, "/", start)
            '%' -> if (next == '=') adv(TT.PERCENTEQ, 1) else Token(TT.PERCENT, "%", start)
            '=' -> when { next == '>' -> adv(TT.ARROW, 1); next == '=' && nn == '=' -> adv(TT.EQEQEQ, 2); next == '=' -> adv(TT.EQEQ, 1); else -> Token(TT.EQ, "=", start) }
            '!' -> when { next == '=' && nn == '=' -> adv(TT.NEQEQ, 2); next == '=' -> adv(TT.NEQ, 1); else -> Token(TT.NOT, "!", start) }
            '<' -> when { next == '<' && nn == '=' -> adv(TT.LSHIFTEQ, 2); next == '<' -> adv(TT.LSHIFT, 1); next == '=' -> adv(TT.LTEQ, 1); else -> Token(TT.LT, "<", start) }
            '>' -> when { next == '>' && nn == '>' && src.getOrNull(pos + 2) == '=' -> adv(TT.URSHIFTEQ, 3); next == '>' && nn == '=' -> adv(TT.RSHIFTEQ, 2); next == '>' && nn == '>' -> adv(TT.URSHIFT, 2); next == '>' -> adv(TT.RSHIFT, 1); next == '=' -> adv(TT.GTEQ, 1); else -> Token(TT.GT, ">", start) }
            '&' -> when { next == '&' && nn == '=' -> adv(TT.ANDANDEQ, 2); next == '&' -> adv(TT.AND, 1); next == '=' -> adv(TT.ANDEQ, 1); else -> Token(TT.AMP, "&", start) }
            '|' -> when { next == '|' && nn == '=' -> adv(TT.OROREQ, 2); next == '|' -> adv(TT.OR, 1); next == '=' -> adv(TT.OREQ, 1); else -> Token(TT.PIPE, "|", start) }
            '^' -> if (next == '=') adv(TT.CARETEQ, 1) else Token(TT.CARET, "^", start)
            '~' -> Token(TT.TILDE, "~", start)
            '.' -> if (next == '.' && nn == '.') adv(TT.SPREAD, 2) else Token(TT.DOT, ".", start)
            ',' -> Token(TT.COMMA, ",", start)
            ';' -> Token(TT.SEMI, ";", start)
            ':' -> Token(TT.COLON, ":", start)
            '?' -> when {
                next == '?' && nn == '=' -> adv(TT.QQEQ, 2)
                next == '?' -> adv(TT.QQ, 1)
                next == '.' && !nn.isDigit() -> adv(TT.QDOT, 1)
                else -> Token(TT.QUESTION, "?", start)
            }
            '(' -> Token(TT.LPAREN, "(", start)
            ')' -> Token(TT.RPAREN, ")", start)
            '{' -> Token(TT.LBRACE, "{", start)
            '}' -> Token(TT.RBRACE, "}", start)
            '[' -> Token(TT.LBRACKET, "[", start)
            ']' -> Token(TT.RBRACKET, "]", start)
            else -> Token(TT.SEMI, "", start) // swallow unknown
        }
        tokens.add(tok)
    }

    fun peek(offset: Int = 0): Token = tokens.getOrElse(idx + offset) { tokens.last() }
    fun consume(): Token = tokens[idx++]
    fun expect(t: TT): Token {
        val tok = consume()
        if (tok.type != t) throw RuntimeException("Expected $t got ${tok.type} ('${tok.raw}') at ${tok.pos}")
        return tok
    }
    fun matchIf(t: TT): Boolean = if (peek().type == t) { consume(); true } else false
    fun mark(): Int = idx
    fun reset(mark: Int) { idx = mark }
}

private sealed class Node
private data class NumLit(val v: Double) : Node()
private data class StrLit(val v: String) : Node()

private data class TemplateExpr(val parts: List<Node>) : Node()
private data class BoolLit(val v: Boolean) : Node()
private object NullLit : Node()
private object UndefinedLit : Node()
private data class Ident(val name: String) : Node()
private data class ArrayLit(val elems: List<Node>) : Node()
// Audit-23 #19: key node is StrLit for static keys, any
// expression for computed keys, null for a spread entry.
private data class ObjLit(val pairs: List<Pair<Node?, Node>>) : Node()
private data class SpreadExpr(val expr: Node) : Node()
private data class GetterExpr(val fn: Node) : Node()
private data class MemberExpr(val obj: Node, val prop: Node, val computed: Boolean, val optional: Boolean = false) : Node()
private data class CallExpr(val callee: Node, val args: List<Node>, val optional: Boolean = false) : Node()
private data class NewExpr(val callee: Node, val args: List<Node>) : Node()
private data class UnaryExpr(val op: String, val expr: Node, val prefix: Boolean) : Node()
private data class BinExpr(val op: String, val left: Node, val right: Node) : Node()
private data class AssignExpr(val op: String, val left: Node, val right: Node) : Node()
private data class CondExpr(val test: Node, val cons: Node, val alt: Node) : Node()
private data class NullishExpr(val left: Node, val right: Node) : Node()
private data class TypeofExpr(val expr: Node) : Node()
private data class SeqExpr(val exprs: List<Node>) : Node()
private data class FuncExpr(val name: String?, val params: List<String>, val body: List<Node>, val restParam: String? = null, val bindName: Boolean = true, val arrow: Boolean = false) : Node()
private data class VarDecl(val decls: List<Pair<String, Node?>>) : Node()
private data class ExprStmt(val expr: Node) : Node()
private data class BlockStmt(val stmts: List<Node>) : Node()
private data class ReturnStmt(val expr: Node?) : Node()
private data class IfStmt(val test: Node, val cons: Node, val alt: Node?) : Node()
private data class WhileStmt(val test: Node, val body: Node) : Node()
private data class ForStmt(val init: Node?, val test: Node?, val update: Node?, val body: Node) : Node()
// Audit-22 #4/#5: loop target may be an identifier, a
// member expression (for (obj.k of arr)), or a destructuring
// pattern (for (const {a, b: c} of arr) / [x, y]).
// Audit-24 #35: entries carry a target NODE (ident, member,
// or nested pattern), an optional default, and a rest flag —
// the old Pair<String,String> dropped defaults, turned rest
// into one element, and could not parse nested/member targets.
private data class DestructEntry(
    val key: String,
    val target: Node,
    val default: Node? = null,
    val rest: Boolean = false,
)
private data class DestructPattern(
    val entries: List<DestructEntry>,
    val isArray: Boolean
) : Node()
private data class ForInStmt(val target: Node, val obj: Node, val body: Node, val declared: Boolean = true) : Node()
private data class ForOfStmt(val target: Node, val obj: Node, val body: Node, val declared: Boolean) : Node()
private object BreakStmt : Node()
private object ContinueStmt : Node()
private data class TryCatch(
    val body: List<Node>,
    val catchParam: String?,
    val catchBody: List<Node>?,
    val finallyBody: List<Node>?,
    val catchPattern: DestructPattern? = null
) : Node()
private data class ThrowStmt(val expr: Node) : Node()
// Audit-23 #18: cases in source order; null test = default.
private data class SwitchStmt(
    val discriminant: Node,
    val cases: List<Pair<Node?, List<Node>>>
) : Node()

private class Parser(private val lex: Lexer) {

    // Audit-27 #1: see JS_MAX_PARSE_DEPTH. Every recursive
    // descent entry point (statement, assignment, unary,
    // primary) counts against one budget, so any nesting
    // shape — blocks, parens, arrays, objects, ternaries,
    // unary chains — trips the same cap.
    private var depth = 0

    private inline fun <T> nested(block: () -> T): T {
        if (++depth > JS_MAX_PARSE_DEPTH) {
            depth--
            throw IllegalStateException("JS nesting exceeds $JS_MAX_PARSE_DEPTH")
        }
        try {
            return block()
        } finally {
            depth--
        }
    }

    // Audit-19 #5: split a template token's raw text into
    // literal and expression parts; each expression source
    // is parsed by a fresh Parser over its own Lexer. An
    // unparseable interpolation degrades to an empty string
    // instead of failing the whole script.
    private fun parseTemplate(raw: String): Node {
        // Audit-20 #8: doubled markers are literal marker
        // chars (an escape decoded to one); single markers
        // delimit expressions.
        val parts = mutableListOf<Node>()
        val lit = StringBuilder()
        fun flushLit() {
            if (lit.isNotEmpty()) {
                parts.add(StrLit(lit.toString()))
                lit.clear()
            }
        }
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '\u0001' && i + 1 < raw.length && raw[i + 1] == '\u0001' -> {
                    lit.append('\u0001')
                    i += 2
                }
                c == '\u0002' && i + 1 < raw.length && raw[i + 1] == '\u0002' -> {
                    lit.append('\u0002')
                    i += 2
                }
                c == '\u0001' -> {
                    flushLit()
                    var j = i + 1
                    val expr = StringBuilder()
                    while (j < raw.length && raw[j] != '\u0002') {
                        expr.append(raw[j])
                        j++
                    }
                    parts.add(parseTemplateExpr(expr.toString()))
                    i = if (j < raw.length) j + 1 else j
                }
                else -> {
                    lit.append(c)
                    i++
                }
            }
        }
        flushLit()
        return TemplateExpr(parts)
    }

    private fun parseTemplateExpr(exprSrc: String): Node {
        fun parseAs(src: String): Node? = try {
            val stmts = Parser(Lexer(src)).parseProgram()
            (stmts.singleOrNull() as? ExprStmt)?.expr
        } catch (e: Exception) {
            null
        } catch (e: StackOverflowError) {
            // Audit-27 #1: a fresh sub-parser resets the
            // depth budget; never let it crash the eval.
            null
        }
        // Audit-20 #9: an interpolation that is not a plain
        // expression statement (object literal, function
        // expression) parses when parenthesized.
        return parseAs(exprSrc) ?: parseAs("($exprSrc)") ?: StrLit("")
    }

    fun parseProgram(): List<Node> {
        val stmts = mutableListOf<Node>()
        while (lex.peek().type != TT.EOF) stmts.add(parseStatement())
        return stmts
    }

    private fun parseStatement(): Node = nested { parseStatementInner() }

    private fun parseStatementInner(): Node {
        return when (lex.peek().type) {
            TT.LBRACE -> parseBlock()
            TT.SEMI -> { lex.consume(); BlockStmt(emptyList()) }
            TT.IDENT -> when (lex.peek().raw) {
                "var", "let", "const" -> parseVarDecl()
                "function" -> parseFunctionDecl()
                "return" -> parseReturn()
                "if" -> parseIf()
                "while" -> parseWhile()
                "for" -> parseFor()
                "break" -> { lex.consume(); lex.matchIf(TT.SEMI); BreakStmt }
                "continue" -> { lex.consume(); lex.matchIf(TT.SEMI); ContinueStmt }
                "try" -> parseTryCatch()
                "switch" -> parseSwitch()
                "throw" -> parseThrow()
                "typeof" -> parseExprStmt()
                else -> parseExprStmt()
            }
            else -> parseExprStmt()
        }
    }

    private fun parseBlock(): BlockStmt {
        lex.expect(TT.LBRACE)
        val stmts = mutableListOf<Node>()
        while (lex.peek().type != TT.RBRACE && lex.peek().type != TT.EOF) stmts.add(parseStatement())
        lex.expect(TT.RBRACE)
        return BlockStmt(stmts)
    }

    private fun parseVarDecl(): VarDecl {
        lex.consume() // var / let / const
        val decls = mutableListOf<Pair<String, Node?>>()
        do {
            val name = lex.expect(TT.IDENT).raw
            val init = if (lex.matchIf(TT.EQ)) parseAssign() else null
            decls.add(name to init)
        } while (lex.matchIf(TT.COMMA))
        lex.matchIf(TT.SEMI)
        return VarDecl(decls)
    }

    private fun parseFunctionDecl(): Node {
        lex.consume() // "function"
        val name = if (lex.peek().type == TT.IDENT) lex.consume().raw else null
        val params = parseParams()
        val body = params.prefix + parseBlock().stmts
        val fn = FuncExpr(name, params.names, body, params.rest, bindName = false)
        return if (name != null) VarDecl(listOf(name to fn)) else fn
    }

    // Audit-23 #16: default values desugar to a body prefix
    // (`if (a === undefined) a = <default>`), rest collects
    // the tail arguments at call time.
    private class ParamList(
        val names: List<String>,
        val prefix: List<Node>,
        val rest: String?
    )

    private fun parseParams(): ParamList {
        lex.expect(TT.LPAREN)
        val params = mutableListOf<String>()
        val prefix = mutableListOf<Node>()
        var rest: String? = null
        while (lex.peek().type != TT.RPAREN && lex.peek().type != TT.EOF) {
            if (lex.matchIf(TT.SPREAD)) {
                rest = lex.expect(TT.IDENT).raw
                // Audit-24 #36: rest must be last.
                if (lex.peek().type == TT.COMMA && lex.peek(1).type != TT.RPAREN)
                    throw RuntimeException("rest parameter must be last")
            } else {
                val name = lex.expect(TT.IDENT).raw
                params.add(name)
                if (lex.matchIf(TT.EQ)) {
                    val def = parseAssign()
                    prefix.add(
                        IfStmt(
                            BinExpr("===", Ident(name), UndefinedLit),
                            ExprStmt(AssignExpr("=", Ident(name), def)),
                            null
                        )
                    )
                }
            }
            if (!lex.matchIf(TT.COMMA)) break
        }
        lex.expect(TT.RPAREN)
        return ParamList(params, prefix, rest)
    }

    private fun parseReturn(): ReturnStmt {
        lex.consume()
        val expr = if (lex.peek().type == TT.SEMI || lex.peek().type == TT.RBRACE || lex.peek().type == TT.EOF) null else parseAssign()
        lex.matchIf(TT.SEMI)
        return ReturnStmt(expr)
    }

    private fun parseIf(): IfStmt {
        lex.consume()
        lex.expect(TT.LPAREN)
        val test = parseAssign()
        lex.expect(TT.RPAREN)
        val cons = parseStatement()
        val alt = if (lex.peek().type == TT.IDENT && lex.peek().raw == "else") { lex.consume(); parseStatement() } else null
        return IfStmt(test, cons, alt)
    }

    private fun parseWhile(): WhileStmt {
        lex.consume()
        lex.expect(TT.LPAREN)
        val test = parseAssign()
        lex.expect(TT.RPAREN)
        return WhileStmt(test, parseStatement())
    }

    private fun parseDestructTarget(): Node =
        if (lex.peek().type == TT.LBRACE || lex.peek().type == TT.LBRACKET) {
            parseDestructPattern()
        } else {
            val t = parseCall()
            if (t !is Ident && t !is MemberExpr)
                throw RuntimeException("invalid destructuring target")
            t
        }

    private fun parseDestructPattern(): DestructPattern {
        return if (lex.matchIf(TT.LBRACE)) {
            val entries = mutableListOf<DestructEntry>()
            while (lex.peek().type != TT.RBRACE && lex.peek().type != TT.EOF) {
                if (lex.matchIf(TT.SPREAD)) {
                    entries.add(DestructEntry("", parseDestructTarget(), rest = true))
                    if (lex.peek().type == TT.COMMA && lex.peek(1).type != TT.RBRACE)
                        throw RuntimeException("rest element must be last")
                } else {
                    val key = when (lex.peek().type) {
                        TT.STRING -> lex.consume().raw
                        TT.NUMBER -> lex.consume().raw
                        else -> lex.expect(TT.IDENT).raw
                    }
                    val target = if (lex.matchIf(TT.COLON)) parseDestructTarget() else Ident(key)
                    val default = if (lex.matchIf(TT.EQ)) parseAssign() else null
                    entries.add(DestructEntry(key, target, default))
                }
                if (!lex.matchIf(TT.COMMA)) break
            }
            lex.expect(TT.RBRACE)
            DestructPattern(entries, isArray = false)
        } else {
            lex.expect(TT.LBRACKET)
            val entries = mutableListOf<DestructEntry>()
            var index = 0
            while (lex.peek().type != TT.RBRACKET && lex.peek().type != TT.EOF) {
                if (lex.peek().type == TT.COMMA) {
                    lex.consume(); index++; continue
                }
                if (lex.matchIf(TT.SPREAD)) {
                    entries.add(DestructEntry(index.toString(), parseDestructTarget(), rest = true))
                    if (lex.peek().type == TT.COMMA && lex.peek(1).type != TT.RBRACKET)
                        throw RuntimeException("rest element must be last")
                } else {
                    val target = parseDestructTarget()
                    val default = if (lex.matchIf(TT.EQ)) parseAssign() else null
                    entries.add(DestructEntry(index.toString(), target, default))
                }
                index++
                if (!lex.matchIf(TT.COMMA)) break
            }
            lex.expect(TT.RBRACKET)
            DestructPattern(entries, isArray = true)
        }
    }

    private fun parseFor(): Node {
        lex.consume()
        lex.expect(TT.LPAREN)
        // for..in check
        if (lex.peek().type == TT.IDENT && (lex.peek().raw == "var" || lex.peek().raw == "let" || lex.peek().raw == "const")) {
            val savedIdx = lex.peek()
            lex.consume()
            if (lex.peek().type == TT.LBRACE || lex.peek().type == TT.LBRACKET) {
                val pattern = parseDestructPattern()
                val isOf = lex.peek().type == TT.IDENT && lex.peek().raw == "of"
                lex.consume() // in / of
                val obj = parseAssign()
                lex.expect(TT.RPAREN)
                return if (isOf) ForOfStmt(pattern, obj, parseStatement(), declared = true)
                else ForInStmt(pattern, obj, parseStatement())
            }
            val varName = lex.expect(TT.IDENT).raw
            if (lex.peek().type == TT.IDENT && lex.peek().raw == "in") {
                lex.consume()
                val obj = parseAssign()
                lex.expect(TT.RPAREN)
                return ForInStmt(Ident(varName), obj, parseStatement())
            }
            // Audit-21 #2: `for (var x of ...)` — parseFor
            // used to fall through to the classic-for
            // reconstruction, where "of" became the loop
            // TEST (an undefined identifier), so the body
            // silently never ran.
            if (lex.peek().type == TT.IDENT && lex.peek().raw == "of") {
                lex.consume()
                val obj = parseAssign()
                lex.expect(TT.RPAREN)
                return ForOfStmt(Ident(varName), obj, parseStatement(), declared = true)
            }
            // backtrack is hard so we just reconstruct as normal for
            // Audit-20 #1: ALL declarators — the old form
            // rebuilt only the first, so a comma left the
            // parser desynced and the whole eval failed.
            val decls = mutableListOf<Pair<String, Node?>>()
            decls.add(varName to if (lex.matchIf(TT.EQ)) parseAssign() else null)
            while (lex.matchIf(TT.COMMA)) {
                val nextName = lex.expect(TT.IDENT).raw
                decls.add(nextName to if (lex.matchIf(TT.EQ)) parseAssign() else null)
            }
            val init: Node = VarDecl(decls)
            lex.matchIf(TT.SEMI)
            val test = if (lex.peek().type != TT.SEMI) parseSeq() else null
            lex.matchIf(TT.SEMI)
            val update = if (lex.peek().type != TT.RPAREN) parseSeq() else null
            lex.expect(TT.RPAREN)
            return ForStmt(init, test, update, parseStatement())
        }
        // Audit-21 #1: `for (k in obj)` with a bare
        // identifier — the old code parsed the init as a
        // sequence expression, turning `in` into a binary
        // operator and then desyncing on the object, which
        // failed the whole eval. Only an identifier directly
        // followed by `in` takes this branch; anything else
        // keeps the classic-for path below.
        if (lex.peek().type == TT.IDENT && lex.peek(1).type == TT.IDENT && (lex.peek(1).raw == "in" || lex.peek(1).raw == "of")) {
            val name = lex.consume().raw
            val isOf = lex.consume().raw == "of"
            val obj = parseAssign()
            lex.expect(TT.RPAREN)
            return if (isOf) ForOfStmt(Ident(name), obj, parseStatement(), declared = false)
            else ForInStmt(Ident(name), obj, parseStatement(), declared = false)
        }
        // Audit-22 #4/#5: undeclared destructuring or member
        // loop target: for ({a} of arr), for (obj.k of arr).
        if (lex.peek().type == TT.LBRACE || lex.peek().type == TT.LBRACKET) {
            val mark = lex.mark()
            val pattern = try { parseDestructPattern() } catch (_: Exception) { null }
            if (pattern != null && lex.peek().type == TT.IDENT &&
                (lex.peek().raw == "in" || lex.peek().raw == "of")
            ) {
                val isOf = lex.consume().raw == "of"
                val obj = parseAssign()
                lex.expect(TT.RPAREN)
                return if (isOf) ForOfStmt(pattern, obj, parseStatement(), declared = false)
                else ForInStmt(pattern, obj, parseStatement(), declared = false)
            }
            lex.reset(mark)
        }
        if (lex.peek().type == TT.IDENT &&
            (lex.peek(1).type == TT.DOT || lex.peek(1).type == TT.LBRACKET)
        ) {
            val mark = lex.mark()
            val target = try { parseCall() } catch (_: Exception) { null }
            if (target is MemberExpr && lex.peek().type == TT.IDENT &&
                (lex.peek().raw == "in" || lex.peek().raw == "of")
            ) {
                val isOf = lex.consume().raw == "of"
                val obj = parseAssign()
                lex.expect(TT.RPAREN)
                return if (isOf) ForOfStmt(target, obj, parseStatement(), declared = false)
                else ForInStmt(target, obj, parseStatement(), declared = false)
            }
            lex.reset(mark)
        }
        // Audit-20 #1: init/update are sequence expressions
        // in JS — parseSeq, not parseAssign, so comma lists
        // work here too.
        val init = if (lex.peek().type != TT.SEMI) parseSeq() else null
        lex.matchIf(TT.SEMI)
        val test = if (lex.peek().type != TT.SEMI) parseSeq() else null
        lex.matchIf(TT.SEMI)
        val update = if (lex.peek().type != TT.RPAREN) parseSeq() else null
        lex.expect(TT.RPAREN)
        return ForStmt(init, test, update, parseStatement())
    }

    private fun parseTryCatch(): TryCatch {
        lex.consume() // "try"
        val body = parseBlock().stmts
        var catchParam: String? = null
        var catchPattern: DestructPattern? = null
        var catchBody: List<Node>? = null
        if (lex.peek().type == TT.IDENT && lex.peek().raw == "catch") {
            lex.consume()
            if (lex.matchIf(TT.LPAREN)) {
                // Audit-25 #28: catch binding may destructure
                // (`catch ({message}) {...}`), not only name.
                if (lex.peek().type == TT.LBRACE || lex.peek().type == TT.LBRACKET) {
                    catchPattern = parseDestructPattern()
                } else {
                    catchParam = lex.expect(TT.IDENT).raw
                }
                lex.expect(TT.RPAREN)
            }
            catchBody = parseBlock().stmts
        }
        val finallyBody = if (lex.peek().type == TT.IDENT && lex.peek().raw == "finally") {
            lex.consume(); parseBlock().stmts
        } else null
        return TryCatch(body, catchParam, catchBody, finallyBody, catchPattern)
    }

    private fun parseSwitch(): SwitchStmt {
        lex.consume() // "switch"
        lex.expect(TT.LPAREN)
        val discriminant = parseSeq()
        lex.expect(TT.RPAREN)
        lex.expect(TT.LBRACE)
        val cases = mutableListOf<Pair<Node?, MutableList<Node>>>()
        while (lex.peek().type != TT.RBRACE && lex.peek().type != TT.EOF) {
            if (lex.peek().type == TT.IDENT && lex.peek().raw == "case") {
                lex.consume()
                val test = parseSeq()
                lex.expect(TT.COLON)
                cases.add(test to mutableListOf())
            } else if (lex.peek().type == TT.IDENT && lex.peek().raw == "default") {
                lex.consume()
                lex.expect(TT.COLON)
                cases.add(null to mutableListOf())
            } else if (cases.isNotEmpty()) {
                cases.last().second.add(parseStatement())
            } else {
                // Statement before the first case: never runs
                // in JS; parse and drop to stay in sync.
                parseStatement()
            }
        }
        lex.expect(TT.RBRACE)
        return SwitchStmt(discriminant, cases.map { it.first to it.second.toList() })
    }

    private fun parseThrow(): ThrowStmt {
        lex.consume()
        val expr = parseAssign()
        lex.matchIf(TT.SEMI)
        return ThrowStmt(expr)
    }

    private fun parseExprStmt(): Node {
        val expr = parseSeq()
        lex.matchIf(TT.SEMI)
        return ExprStmt(expr)
    }

    private fun parseSeq(): Node {
        val first = parseAssign()
        if (lex.peek().type != TT.COMMA) return first
        val exprs = mutableListOf(first)
        while (lex.matchIf(TT.COMMA)) exprs.add(parseAssign())
        return SeqExpr(exprs)
    }

    private fun parseAssign(): Node = nested { parseAssignInner() }

    private fun parseAssignInner(): Node {
        // Audit-23 #17: arrow functions. `x => body` and
        // `(a, b) => body`; the parenthesised form needs a
        // speculative param parse with rewind, since `(a + b)`
        // is just a grouped expression. Expression bodies
        // desugar to a return. (`this` is not captured the
        // way real arrows do — a documented approximation;
        // deobfuscation arrows rarely rely on it.)
        if (lex.peek().type == TT.IDENT && lex.peek(1).type == TT.ARROW) {
            val param = lex.consume().raw
            lex.consume() // =>
            return parseArrowBody(listOf(param), emptyList(), null)
        }
        if (lex.peek().type == TT.LPAREN) {
            val mark = lex.mark()
            val params = try {
                parseParams()
            } catch (e: Exception) {
                null
            }
            if (params != null && lex.peek().type == TT.ARROW) {
                lex.consume() // =>
                return parseArrowBody(params.names, params.prefix, params.rest)
            }
            lex.reset(mark)
        }
        val left = parseTernary()
        val op = when (lex.peek().type) {
            TT.EQ -> "="; TT.PLUSEQ -> "+="; TT.MINUSEQ -> "-="; TT.STAREQ -> "*="; TT.SLASHEQ -> "/="; TT.PERCENTEQ -> "%="; TT.POWEQ -> "**="
            TT.ANDEQ -> "&="; TT.OREQ -> "|="; TT.CARETEQ -> "^="; TT.LSHIFTEQ -> "<<="; TT.RSHIFTEQ -> ">>="; TT.URSHIFTEQ -> ">>>="
            TT.QQEQ -> "??="; TT.ANDANDEQ -> "&&="; TT.OROREQ -> "||="
            else -> return left
        }
        lex.consume()
        return AssignExpr(op, left, parseAssign())
    }

    private fun parseArrowBody(
        names: List<String>,
        prefix: List<Node>,
        rest: String?
    ): Node {
        val body = if (lex.peek().type == TT.LBRACE) {
            parseBlock().stmts
        } else {
            listOf(ReturnStmt(parseAssign()))
        }
        return FuncExpr(null, names, prefix + body, rest, arrow = true)
    }

    private fun parseTernary(): Node {
        val test = parseNullish()
        if (!lex.matchIf(TT.QUESTION)) return test
        val cons = parseAssign()
        lex.expect(TT.COLON)
        return CondExpr(test, cons, parseAssign())
    }

    // Audit-21 #3: `??` — binds looser than ||/&& here;
    // real JS also forbids mixing them unparenthesized,
    // which this interpreter does not enforce.
    private fun parseNullish(): Node {
        var left = parseOr()
        while (lex.matchIf(TT.QQ)) {
            left = NullishExpr(left, parseOr())
        }
        return left
    }

    private fun parseOr(): Node = parseBin(::parseAnd, TT.OR to "||")
    private fun parseAnd(): Node = parseBin(::parseBitor, TT.AND to "&&")
    private fun parseBitor(): Node = parseBin(::parseBitxor, TT.PIPE to "|")
    private fun parseBitxor(): Node = parseBin(::parseBitand, TT.CARET to "^")
    private fun parseBitand(): Node = parseBin(::parseEq, TT.AMP to "&")
    private fun parseEq(): Node = parseBin(::parseRel, TT.EQEQ to "==", TT.EQEQEQ to "===", TT.NEQ to "!=", TT.NEQEQ to "!==")
    private fun parseRel(): Node {
        var left = parseShift()
        while (true) {
            left = when {
                lex.peek().type == TT.LT -> { lex.consume(); BinExpr("<", left, parseShift()) }
                lex.peek().type == TT.LTEQ -> { lex.consume(); BinExpr("<=", left, parseShift()) }
                lex.peek().type == TT.GT -> { lex.consume(); BinExpr(">", left, parseShift()) }
                lex.peek().type == TT.GTEQ -> { lex.consume(); BinExpr(">=", left, parseShift()) }
                lex.peek().type == TT.IDENT && lex.peek().raw == "in" -> { lex.consume(); BinExpr("in", left, parseShift()) }
                lex.peek().type == TT.IDENT && lex.peek().raw == "instanceof" -> { lex.consume(); BinExpr("instanceof", left, parseShift()) }
                else -> break
            }
        }
        return left
    }
    private fun parseShift(): Node = parseBin(::parseAdd, TT.LSHIFT to "<<", TT.RSHIFT to ">>", TT.URSHIFT to ">>>")
    private fun parseAdd(): Node = parseBin(::parseMul, TT.PLUS to "+", TT.MINUS to "-")
    private fun parseMul(): Node = parseBin(::parsePow, TT.STAR to "*", TT.SLASH to "/", TT.PERCENT to "%")

    /** `**` binds tighter than `* / %` and is right-associative: `2 ** 3 ** 2 == 2 ** (3 ** 2)`. */
    private fun parsePow(): Node {
        val base = parseUnary()
        if (lex.peek().type == TT.POW) {
            lex.consume()
            return BinExpr("**", base, parsePow())
        }
        return base
    }

    private fun parseBin(next: () -> Node, vararg ops: Pair<TT, String>): Node {
        var left = next()
        while (true) {
            val op = ops.firstOrNull { it.first == lex.peek().type } ?: break
            lex.consume()
            left = BinExpr(op.second, left, next())
        }
        return left
    }

    private fun parseUnary(): Node = nested { parseUnaryInner() }

    private fun parseUnaryInner(): Node {
        return when (lex.peek().type) {
            TT.MINUS -> { lex.consume(); UnaryExpr("-", parseUnary(), true) }
            TT.PLUS -> { lex.consume(); UnaryExpr("+", parseUnary(), true) }
            TT.NOT -> { lex.consume(); UnaryExpr("!", parseUnary(), true) }
            TT.TILDE -> { lex.consume(); UnaryExpr("~", parseUnary(), true) }
            TT.PLUSPLUS -> { lex.consume(); UnaryExpr("++", parsePostfix(), true) }
            TT.MINUSMINUS -> { lex.consume(); UnaryExpr("--", parsePostfix(), true) }
            TT.IDENT -> when (lex.peek().raw) {
                "typeof" -> { lex.consume(); TypeofExpr(parseUnary()) }
                "void" -> { lex.consume(); parseUnary(); UndefinedLit }
                // Audit-25 #40: delete used to desync the parser.
                "delete" -> { lex.consume(); UnaryExpr("delete", parseUnary(), true) }
                "new" -> parseNew()
                else -> parsePostfix()
            }
            else -> parsePostfix()
        }
    }

    private fun parseNew(): Node {
        lex.consume() // "new"
        // Audit-25 #30: the callee is a member expression —
        // `new ns.Foo()` used to parse as `(new ns).Foo()`
        // because only a primary was consumed before the
        // argument list was looked for.
        var callee: Node = if (lex.peek().type == TT.IDENT && lex.peek().raw == "new") {
            parseNew()
        } else {
            parsePrimary()
        }
        while (true) {
            callee = when (lex.peek().type) {
                TT.DOT, TT.QDOT -> {
                    lex.consume()
                    if (lex.peek().type == TT.LBRACKET) {
                        lex.consume()
                        val prop = parseAssign()
                        lex.expect(TT.RBRACKET)
                        MemberExpr(callee, prop, true)
                    } else {
                        MemberExpr(callee, StrLit(lex.expect(TT.IDENT).raw), false)
                    }
                }
                TT.LBRACKET -> {
                    lex.consume()
                    val prop = parseAssign()
                    lex.expect(TT.RBRACKET)
                    MemberExpr(callee, prop, true)
                }
                else -> break
            }
        }
        val args = if (lex.peek().type == TT.LPAREN) parseArgs() else emptyList()
        var expr: Node = NewExpr(callee, args)
        // Allow member access and calls on the constructed object: new Foo().bar, new Foo()[0]
        while (true) {
            expr = when (lex.peek().type) {
                TT.DOT -> {
                    lex.consume()
                    val prop = lex.expect(TT.IDENT).raw
                    MemberExpr(expr, StrLit(prop), false)
                }
                TT.LBRACKET -> {
                    lex.consume()
                    val prop = parseAssign()
                    lex.expect(TT.RBRACKET)
                    MemberExpr(expr, prop, true)
                }
                TT.QDOT -> {
                    lex.consume()
                    if (lex.peek().type == TT.LBRACKET) {
                        lex.consume()
                        val prop = parseAssign()
                        lex.expect(TT.RBRACKET)
                        MemberExpr(expr, prop, true, optional = true)
                    } else {
                        val prop = lex.expect(TT.IDENT).raw
                        MemberExpr(expr, StrLit(prop), false, optional = true)
                    }
                }
                TT.LPAREN -> CallExpr(expr, parseArgs())
                else -> break
            }
        }
        return expr
    }

    private fun parsePostfix(): Node {
        var expr = parseCall()
        while (true) {
            expr = when (lex.peek().type) {
                TT.PLUSPLUS -> { lex.consume(); UnaryExpr("++", expr, false) }
                TT.MINUSMINUS -> { lex.consume(); UnaryExpr("--", expr, false) }
                else -> break
            }
        }
        return expr
    }

    private fun parseCall(): Node {
        var expr = parsePrimary()
        // Audit-22 #3: once an optional link appears, the
        // rest of the chain short-circuits with it — later
        // computed keys and call arguments must not evaluate
        // on a nullish base. Marking later links optional
        // gives exactly that in evalMember/evalCall.
        var chainOptional = false
        while (true) {
            expr = when (lex.peek().type) {
                TT.LPAREN -> CallExpr(expr, parseArgs(), optional = chainOptional)
                TT.DOT -> {
                    lex.consume()
                    val prop = lex.expect(TT.IDENT).raw
                    MemberExpr(expr, StrLit(prop), false, optional = chainOptional)
                }
                TT.LBRACKET -> {
                    lex.consume()
                    val prop = parseAssign()
                    lex.expect(TT.RBRACKET)
                    MemberExpr(expr, prop, true, optional = chainOptional)
                }
                TT.QDOT -> {
                    lex.consume()
                    chainOptional = true
                    when (lex.peek().type) {
                        TT.LBRACKET -> {
                            lex.consume()
                            val prop = parseAssign()
                            lex.expect(TT.RBRACKET)
                            MemberExpr(expr, prop, true, optional = true)
                        }
                        TT.LPAREN -> CallExpr(expr, parseArgs(), optional = true)
                        else -> {
                            val prop = lex.expect(TT.IDENT).raw
                            MemberExpr(expr, StrLit(prop), false, optional = true)
                        }
                    }
                }
                else -> break
            }
        }
        return expr
    }

    private fun parseArgs(): List<Node> {
        lex.expect(TT.LPAREN)
        val args = mutableListOf<Node>()
        while (lex.peek().type != TT.RPAREN && lex.peek().type != TT.EOF) {
            // Audit-23 #19: spread argument f(...a)
            args.add(
                if (lex.matchIf(TT.SPREAD)) SpreadExpr(parseAssign())
                else parseAssign()
            )
            if (!lex.matchIf(TT.COMMA)) break
        }
        lex.expect(TT.RPAREN)
        return args
    }

    private fun parsePrimary(): Node = nested { parsePrimaryInner() }

    private fun parsePrimaryInner(): Node {
        val tok = lex.peek()
        return when (tok.type) {
            TT.NUMBER -> {
                lex.consume()
                val raw = tok.raw
                val value = when {
                    raw.startsWith("0x") || raw.startsWith("0X") ->
                        raw.drop(2).toLongOrNull(16)?.toDouble() ?: Double.NaN
                    // Legacy octal literal, a leading zero followed only by octal digits
                    // (0-7), e.g. "010" == 8. If any digit is 8/9 it's just decimal ("08" == 8).
                    raw.length > 1 && raw[0] == '0' && raw.all { it in '0'..'7' } ->
                        raw.toLongOrNull(8)?.toDouble() ?: Double.NaN
                    else -> raw.toDoubleOrNull() ?: Double.NaN
                }
                NumLit(value)
            }
            TT.STRING -> { lex.consume(); StrLit(tok.raw) }
            TT.TEMPLATE -> { lex.consume(); parseTemplate(tok.raw) }
            TT.LPAREN -> {
                lex.consume()
                val expr = parseSeq()
                lex.expect(TT.RPAREN)
                expr
            }
            TT.LBRACKET -> {
                lex.consume()
                val elems = mutableListOf<Node>()
                while (lex.peek().type != TT.RBRACKET && lex.peek().type != TT.EOF) {
                    if (lex.peek().type == TT.COMMA) {
                        // Elision, a "hole" in the array, e.g. the middle slot of [1,,3].
                        // Reads back as undefined but still occupies a slot/length.
                        elems.add(UndefinedLit)
                        lex.consume()
                    } else {
                        // Audit-23 #19: spread element [...a]
                        elems.add(
                            if (lex.matchIf(TT.SPREAD)) SpreadExpr(parseAssign())
                            else parseAssign()
                        )
                        if (lex.peek().type == TT.COMMA) lex.consume() else break
                    }
                }
                lex.expect(TT.RBRACKET)
                ArrayLit(elems)
            }
            TT.LBRACE -> {
                lex.consume()
                val pairs = mutableListOf<Pair<Node?, Node>>()
                while (lex.peek().type != TT.RBRACE && lex.peek().type != TT.EOF) {
                    when {
                        // {...o} spread
                        lex.matchIf(TT.SPREAD) ->
                            pairs.add(null to parseAssign())
                        // {[expr]: value} computed key
                        lex.peek().type == TT.LBRACKET -> {
                            lex.consume()
                            val key = parseAssign()
                            lex.expect(TT.RBRACKET)
                            lex.expect(TT.COLON)
                            pairs.add(key to parseAssign())
                        }
                        else -> {
                            val keyTok = lex.consume()
                            val key = keyTok.raw
                            when {
                                // {get x() {...}} / {set x(v) {...}}
                                // Getter is evaluated once at
                                // literal creation (approximation);
                                // setter is kept as a method.
                                (key == "get" || key == "set") &&
                                    lex.peek().type == TT.IDENT -> {
                                    val prop = lex.consume().raw
                                    val params = parseParams()
                                    val fn = FuncExpr(
                                        prop, params.names,
                                        params.prefix + parseBlock().stmts,
                                        params.rest
                                    )
                                    pairs.add(
                                        StrLit(prop) to
                                            if (key == "get") GetterExpr(fn) else fn
                                    )
                                }
                                // {m(a) {...}} method shorthand
                                lex.peek().type == TT.LPAREN -> {
                                    val params = parseParams()
                                    pairs.add(
                                        StrLit(key) to FuncExpr(
                                            key, params.names,
                                            params.prefix + parseBlock().stmts,
                                            params.rest
                                        )
                                    )
                                }
                                // {x: value}
                                lex.matchIf(TT.COLON) ->
                                    pairs.add(StrLit(key) to parseAssign())
                                // {x} shorthand
                                else -> pairs.add(StrLit(key) to Ident(key))
                            }
                        }
                    }
                    lex.matchIf(TT.COMMA)
                }
                lex.expect(TT.RBRACE)
                ObjLit(pairs)
            }
            TT.IDENT -> {
                val name = tok.raw
                lex.consume()
                when (name) {
                    "true" -> BoolLit(true)
                    "false" -> BoolLit(false)
                    "null" -> NullLit
                    "undefined" -> UndefinedLit
                    "function" -> {
                        val fname = if (lex.peek().type == TT.IDENT) lex.consume().raw else null
                        val params = parseParams()
                        FuncExpr(fname, params.names, params.prefix + parseBlock().stmts, params.rest)
                    }
                    else -> Ident(name)
                }
            }
            else -> { lex.consume(); UndefinedLit }
        }
    }
}

private class ReturnSignal(val value: Any?) : Throwable()
private object BreakSignal : Throwable()
private object ContinueSignal : Throwable()
private class ThrowSignal(val value: Any?) : Throwable()

/**
 * Thrown when the enclosing [CoroutineScope] is cancelled (e.g. by [withTimeout]).
 * Extends [CancellationException] so coroutines recognize and handle it correctly.
 *
 * We use a dedicated subclass rather than [CancellationException] directly so that
 * tests can use [assertFailsWith]<[JsCancellationException]> to verify that cancellation
 * originated from the interpreter's scope check rather than some other source. The class
 * is [internal] rather than private for the same reason.
 *
 * The [TryCatch] handler in [JsInterpreter.execNode] explicitly rethrows this before
 * its generic `catch (Exception)` clause, so a JS script's own try/catch block cannot
 * swallow it and keep a cancelled loop alive.
 */
@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
internal class JsCancellationException(message: String) : CancellationException(message)

/**
 * Internal signal thrown once a script exceeds its execution budget (time or instruction
 * count), or the enclosing [CoroutineScope] has been cancelled.
 *
 * Deliberately extends [Throwable] rather than [Exception]. The interpreter's own
 * `try`/`catch` node handling (see [JsInterpreter.execNode]'s `TryCatch` branch) only catches
 * `Exception`, so a JS script can't wrap an infinite loop in its own try/catch and swallow this,
 * keeping the loop alive forever.
 */
private class JsExecutionLimitExceeded(message: String) : Throwable(message)

// Audit-16 #3: JS ToInt32/ToUint32 — truncate toward zero,
// wrap modulo 2^32, then sign-adjust. (Kotlin's
// Double.toInt() saturates instead of wrapping, and the
// bitwise operators used raw Longs, so 32-bit hash math
// in deobfuscation scripts computed wrong values.)
private fun toInt32(v: Any?): Int {
    val n = toNumber(v)
    if (n.isNaN() || n.isInfinite() || n == 0.0) return 0
    // Audit-17 #4: truncate the fraction FIRST (JS
    // ToIntegerOrInfinity), then wrap — Audit-16 #3 wrapped
    // first, so fractions just under a wrap boundary landed
    // one off (e.g. 2147483648.5 -> -2147483647, JS -2147483648).
    val wrapped = ((truncate(n) % 4294967296.0) + 4294967296.0) % 4294967296.0
    return if (wrapped >= 2147483648.0) (wrapped - 4294967296.0).toInt()
    else wrapped.toInt()
}

private fun toUint32(v: Any?): Long {
    val n = toNumber(v)
    if (n.isNaN() || n.isInfinite() || n == 0.0) return 0L
    return (((truncate(n) % 4294967296.0) + 4294967296.0) % 4294967296.0).toLong()
}

// Audit-16 #8: Double.toLong() saturates at 2^63, so
// String(1e21) printed Long.MAX_VALUE's digits. JS prints
// the full digits below 1e21 and exponential form from
// 1e21 up; expand/convert Kotlin's scientific form there.
private fun integralDoubleToJsString(v: Double): String {
    if (abs(v) < 9.223372036854776e18) return v.toLong().toString()
    val raw = v.toString()
    val ePos = raw.indexOf('E')
    if (ePos == -1) return raw
    val exp = raw.substring(ePos + 1).toInt()
    if (abs(v) >= 1e21) {
        var mantissa = raw.substring(0, ePos)
        if (mantissa.endsWith(".0")) mantissa = mantissa.dropLast(2)
        return mantissa + "e+" + exp
    }
    val digits = raw.substring(0, ePos).replace(".", "")
        .replace("-", "").trimEnd('0')
    val sign = if (v < 0) "-" else ""
    return sign + digits.padEnd(exp + 1, '0')
}

private fun parseFloatPrefix(s: String): Double {
    var i = 0
    while (i < s.length && s[i].isWhitespace()) i++
    val start = i
    if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
    if (s.startsWith("Infinity", i)) {
        return if (s.getOrNull(start) == '-') Double.NEGATIVE_INFINITY
        else Double.POSITIVE_INFINITY
    }
    var sawDigit = false
    var sawDot = false
    while (i < s.length) {
        val c = s[i]
        if (c.isDigit()) {
            sawDigit = true; i++
        } else if (c == '.' && !sawDot) {
            sawDot = true; i++
        } else break
    }
    if (!sawDigit) return Double.NaN
    var end = i
    if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
        var j = i + 1
        if (j < s.length && (s[j] == '+' || s[j] == '-')) j++
        var expDigits = false
        while (j < s.length && s[j].isDigit()) {
            expDigits = true; j++
        }
        if (expDigits) end = j
    }
    return s.substring(start, end).toDoubleOrNull() ?: Double.NaN
}

private fun toNumber(v: Any?): Double = when (v) {
    null -> 0.0 // In JS Number(null) === 0
    is Unit -> Double.NaN // In JS Number(undefined) === NaN
    is Double -> v
    is Boolean -> if (v) 1.0 else 0.0
    is String -> stringToNumber(v)
    is JsList -> stringToNumber(toJsString(v))
    else -> Double.NaN
}

/**
 * Returns the numeric value of [c] in the given [radix] (2..36), or -1 if [c] isn't a valid
 * digit for that radix. Only handles ASCII '0'-'9'/'a'-'z'/'A'-'Z', which is all JS
 * number syntax (and parseInt) ever recognizes anyway.
 */
private fun digitValue(c: Char, radix: Int): Int {
    val d = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'z' -> c - 'a' + 10
        in 'A'..'Z' -> c - 'A' + 10
        else -> return -1
    }
    return if (d < radix) d else -1
}

/** Mirrors the JS ToNumber(string) abstract operation closely enough for our use-cases. */
private fun stringToNumber(s: String): Double {
    val trimmed = s.trim()
    if (trimmed.isEmpty()) return 0.0 // In JS Number("") === 0, Number("   ") === 0
    when (trimmed) {
        "Infinity", "+Infinity" -> return Double.POSITIVE_INFINITY
        "-Infinity" -> return Double.NEGATIVE_INFINITY
    }
    return when {
        trimmed.startsWith("0x") || trimmed.startsWith("0X") -> trimmed.drop(2).toLongOrNull(16)?.toDouble() ?: Double.NaN
        trimmed.startsWith("0o") || trimmed.startsWith("0O") -> trimmed.drop(2).toLongOrNull(8)?.toDouble() ?: Double.NaN
        trimmed.startsWith("0b") || trimmed.startsWith("0B") -> trimmed.drop(2).toLongOrNull(2)?.toDouble() ?: Double.NaN
        else -> trimmed.toDoubleOrNull() ?: Double.NaN
    }
}

private fun toBoolean(v: Any?): Boolean = when (v) {
    null, is Unit -> false
    is Boolean -> v
    is Double -> v != 0.0 && !v.isNaN()
    is String -> v.isNotEmpty()
    is JsList -> true
    is JsObject -> true
    else -> true
}

private fun toJsString(v: Any?): String = toJsString(v, mutableSetOf())

private fun toJsString(
    v: Any?,
    seen: MutableSet<Any>,
    depth: Int = 0,
): String = when {
    // Audit-27 #1: a list nested by a loop (a = [a]) is
    // not cyclic, so `seen` never trips; cap the depth.
    depth > JS_MAX_STRINGIFY_DEPTH -> ""
    else -> when (v) {
    null -> "null"
    is Unit -> "undefined"
    is Boolean -> v.toString()
    is Double -> if (v == floor(v) && !v.isInfinite()) integralDoubleToJsString(v) else nonIntegralDoubleToJsString(v)
    is String -> v
    // Audit-25 #4: joining a list is a result allocation like
    // any other (a list of capped strings joins to far more),
    // and a self-referential list must not recurse forever —
    // JS renders the cyclic element as the empty string.
    is JsList -> if (!seen.add(v)) "" else try {
        cappedJoin(
            v.elements.map {
                if (it == null || it is Unit) "" else toJsString(it, seen, depth + 1)
            },
            ","
        )
    } finally {
        seen.remove(v)
    }
    is JsObject -> "[object Object]"
    is NativeFn -> v.toString()
    is JsFunction -> "function ${v.name ?: ""}() { [native code] }"
    else -> v.toString()
    }
}

/** Array.prototype.join/toString: holes/null/undefined/cyclic elements are "". */
private fun cappedArrayJoin(list: JsList, separator: String): String {
    val seen = mutableSetOf<Any>(list)
    return cappedJoin(
        list.elements.map { if (it == null || it is Unit) "" else toJsString(it, seen) },
        separator
    )
}

// Audit-19 #6: JS Number-to-String for non-integers —
// plain decimal inside [1e-6, 1e21), exponential outside,
// never Kotlin's "1.0E-4" shape. (0.0001 -> "0.0001",
// 1.5e-7 -> "1.5e-7".)
private fun nonIntegralDoubleToJsString(v: Double): String {
    if (v.isNaN()) return "NaN"
    if (v.isInfinite()) return if (v > 0) "Infinity" else "-Infinity"
    val bd = java.math.BigDecimal.valueOf(v).stripTrailingZeros()
    val digits = bd.unscaledValue().abs().toString()
    val exp = digits.length - bd.scale() - 1
    val sign = if (v < 0) "-" else ""
    return if (exp in -6..20) {
        sign + bd.abs().toPlainString()
    } else {
        val mantissa =
            if (digits.length == 1) digits
            else digits.substring(0, 1) + "." + digits.substring(1)
        sign + mantissa + "e" + (if (exp >= 0) "+" else "") + exp
    }
}

// Audit-19 #7 helpers: JS replacement-string expansion
// ($$, $&, $`, $') for the string replace methods. No
// capture groups exist for string patterns, so $n stays
// literal, as in JS.
private fun expandDollarReplacement(
    replacement: String,
    match: String,
    prefix: String,
    suffix: String,
): String {
    // Audit-25 #4: $`/$' expansion copies the whole prefix or
    // suffix per match — check before each append, not after
    // the allocation has already happened.
    val sb = StringBuilder()
    fun appendCapped(s: String) {
        checkJsNativeSize(sb.length.toLong() + s.length, "replace expansion", s.length.toLong())
        sb.append(s)
    }
    var i = 0
    while (i < replacement.length) {
        val c = replacement[i]
        if (c == '$' && i + 1 < replacement.length) {
            when (replacement[i + 1]) {
                '$' -> { appendCapped("$"); i += 2 }
                '&' -> { appendCapped(match); i += 2 }
                '`' -> { appendCapped(prefix); i += 2 }
                '\'' -> { appendCapped(suffix); i += 2 }
                else -> { appendCapped(c.toString()); i++ }
            }
        } else {
            appendCapped(c.toString()); i++
        }
    }
    return sb.toString()
}

private fun jsReplaceFirst(source: String, pattern: String, replacement: String): String {
    val idx = source.indexOf(pattern)
    if (idx == -1) return source
    val expanded = expandDollarReplacement(
        replacement, pattern,
        source.substring(0, idx), source.substring(idx + pattern.length)
    )
    checkJsNativeSize(
        source.length.toLong() - pattern.length + expanded.length, "replace"
    )
    return source.substring(0, idx) + expanded + source.substring(idx + pattern.length)
}

private fun jsReplaceAll(source: String, pattern: String, replacement: String): String {
    // Audit-20 #10: the empty-pattern shortcut skipped $
    // expansion entirely; JS inserts the (expanded)
    // replacement at both ends and between every char,
    // with $& bound to the empty match.
    // Audit-25 #4: replaceAll multiplies the replacement by
    // the match count; cap the accumulated result as it grows.
    val sb = StringBuilder()
    fun appendCapped(s: String) {
        checkJsNativeSize(sb.length.toLong() + s.length, "replaceAll", s.length.toLong())
        sb.append(s)
    }
    if (pattern.isEmpty()) {
        for (idx in 0..source.length) {
            appendCapped(
                expandDollarReplacement(
                    replacement, "",
                    source.substring(0, idx), source.substring(idx)
                )
            )
            if (idx < source.length) appendCapped(source[idx].toString())
        }
        return sb.toString()
    }
    var i = 0
    while (true) {
        val idx = source.indexOf(pattern, i)
        if (idx == -1) {
            appendCapped(source.substring(i))
            break
        }
        appendCapped(source.substring(i, idx))
        appendCapped(
            expandDollarReplacement(
                replacement, pattern,
                source.substring(0, idx), source.substring(idx + pattern.length)
            )
        )
        i = idx + pattern.length
    }
    return sb.toString()
}

private fun strictEq(a: Any?, b: Any?): Boolean = when {
    a is Double && b is Double -> a == b
    a is String && b is String -> a == b
    a is Boolean && b is Boolean -> a == b
    a == null && b == null -> true
    a is Unit && b is Unit -> true
    else -> a === b
}

private fun looseEq(a: Any?, b: Any?): Boolean {
    if (strictEq(a, b)) return true
    // null == undefined
    val aNullish = a == null || a is Unit
    val bNullish = b == null || b is Unit
    if (aNullish || bNullish) return aNullish && bNullish
    // number coercion
    val an = a is Double || a is Boolean
    val bn = b is Double || b is Boolean
    if (an || bn) return toNumber(a) == toNumber(b)
    if (a is String || b is String) return toJsString(a) == toJsString(b)
    return false
}

private class JsList(val elements: MutableList<Any?> = mutableListOf()) {
    init {
        // Audit-25 #4: no construction path may smuggle in a
        // list past the cap (concat/flat/spread build through
        // here; in-place growth checks at the mutation site).
        checkJsNativeSize(elements.size.toLong(), "list")
    }

    // Audit-21 #7: negative indices are ordinary named
    // properties in JS (`a[-1] = 5` sets property "-1",
    // length unchanged) — kept apart from the elements.
    val negProps: MutableMap<Int, Any?> = mutableMapOf()
    // Audit-24 #35: named properties (a.foo = 1) were dropped.
    val props: MutableMap<String, Any?> = mutableMapOf()
    var length: Int
        get() = elements.size
        set(v) {
            // Audit-14 #2: same single-statement allocation the
            // Audit-13 #12 cap exists for — `a.length = 2e9` grew
            // the list with no cap and no budget check inside
            // the loop. Enforce the same limit here.
            if (v !in 0..JS_MAX_NATIVE_SIZE) {
                throw JsExecutionLimitExceeded("list length $v exceeds max native size of $JS_MAX_NATIVE_SIZE")
            }
            if (v > elements.size) {
                chargeJsAllocation((v - elements.size).toLong())
            }
            while (elements.size < v) elements.add(Unit)
            while (elements.size > v) elements.removeAt(elements.size - 1)
        }

    operator fun get(idx: Int): Any? =
        if (idx < 0) negProps[idx] ?: Unit else elements.getOrElse(idx) { Unit }
    operator fun set(idx: Int, v: Any?) {
        // Audit-21 #7: a negative index used to throw here
        // and abort the whole eval; it is a named property.
        if (idx < 0) {
            if (!negProps.containsKey(idx)) {
                checkJsNativeSize(negProps.size.toLong() + 1, "object", 1)
            }
            negProps[idx] = v
            return
        }
        // Audit-14 #2: sparse-index assignment is the same
        // bypass — `a[2e9] = 1` padded the list to the index.
        if (idx !in 0 until JS_MAX_NATIVE_SIZE) {
            throw JsExecutionLimitExceeded("list index $idx exceeds max native size of $JS_MAX_NATIVE_SIZE")
        }
        if (idx >= elements.size) {
            chargeJsAllocation((idx - elements.size + 1).toLong())
        }
        while (elements.size <= idx) elements.add(Unit)
        elements[idx] = v
    }
}

private class JsObject(
    val props: MutableMap<String, Any?> = mutableMapOf(),
    var constructor: JsFunction? = null,
    // Audit-25 #30: the prototype object captured at
    // construction time (replacing Foo.prototype later must
    // not retroactively change existing instances).
    var proto: JsObject? = null
) {
    init {
        checkJsNativeSize(props.size.toLong(), "object")
    }
}

private class JsFunction(
    val name: String?,
    val params: List<String>,
    val body: List<Node>,
    val closure: Scope,
    val restParam: String? = null,
    val bindName: Boolean = true,
    val arrow: Boolean = false,
    // Audit-25 #30: functions are objects — Foo.prototype and
    // arbitrary Foo.x properties live here.
    val props: MutableMap<String, Any?> = mutableMapOf(),
)

private class Scope(val parent: Scope? = null, val isFunctionRoot: Boolean = false) {
    val vars = mutableMapOf<String, Any?>()

    // Audit-19 #2: the scope `var` declarations belong to —
    // the nearest function (or global) scope, not the
    // innermost block.
    fun functionScope(): Scope =
        if (isFunctionRoot || parent == null) this else parent.functionScope()

    fun get(name: String): Any? {
        if (vars.containsKey(name)) return vars[name]
        return parent?.get(name) ?: Unit
    }

    fun contains(name: String): Boolean =
        vars.containsKey(name) || parent?.contains(name) == true

    fun set(name: String, value: Any?) {
        val scope = findOwner(name)
        // Audit-21 #5: an assignment to a name nobody
        // declared is a sloppy-mode GLOBAL in JS. The old
        // fallback defined it in the CURRENT scope, so a
        // global created inside a function vanished when
        // the function returned.
        if (scope != null) scope.vars[name] = value else rootScope().define(name, value)
    }

    private fun rootScope(): Scope = parent?.rootScope() ?: this

    fun define(name: String, value: Any?) {
        // Audit-25 #4: generated names (eval in a loop) grow
        // this map without any single big allocation.
        if (!vars.containsKey(name)) {
            checkJsNativeSize(vars.size.toLong() + 1, "scope", 1)
        }
        vars[name] = value
    }

    private fun findOwner(name: String): Scope? =
        if (vars.containsKey(name)) this else parent?.findOwner(name)
}

// Audit-15 #6: CharSequence that aborts regex matching
// once a deadline passes. java.util.regex reads the input
// exclusively through these methods while backtracking,
// so a check every few thousand accesses bounds even a
// catastrophic pattern by the eval budget. (On targets
// whose regex engine copies the input first this simply
// degrades to the old behaviour — never worse.)
private class JsDeadlineExceeded : RuntimeException()

private class DeadlineCharSequence(
    private val delegate: String,
    private val deadline: TimeMark,
) : CharSequence {
    private var accesses = 0

    private fun checkDeadline() {
        if (++accesses % 4096 == 0 && deadline.hasPassedNow()) {
            throw JsDeadlineExceeded()
        }
    }

    override val length: Int
        get() {
            checkDeadline()
            return delegate.length
        }

    override fun get(index: Int): Char {
        checkDeadline()
        return delegate[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        checkDeadline()
        return delegate.subSequence(startIndex, endIndex)
    }

    override fun toString(): String = delegate
}

private class JsInterpreter(
    private val maxExecutionTime: Duration = JS_DEFAULT_MAX_EXECUTION_TIME,
    private val maxInstructions: Long = JS_DEFAULT_MAX_INSTRUCTIONS,
    private val scope: CoroutineScope? = null,
) {
    private val globalScope = Scope(isFunctionRoot = true)

    // Audit-25 #30: identity marker for the global eval, so
    // evalCall can tell a DIRECT eval (runs in the caller's
    // scope) from an indirect one through an alias (global).
    private val evalNativeFn = NativeFn({ args ->
        val code = args.getOrNull(0)
        if (code is String) evalInternal(code) else code
    }, "eval")

    // Execution budget, reset at the start of every top-level eval() call.
    private var instructionCount = 0L

    // Audit-27 #1: live JS call / expression nesting.
    private var callDepth = 0
    private var evalExprDepth = 0
    private var startMark: TimeMark = TimeSource.Monotonic.markNow()

    init { installGlobals() }

    private fun installGlobals() {
        val mathObj = JsObject(mutableMapOf(
            "PI" to PI, "E" to E,
            "floor" to nativeFn("floor") { args -> floor(toNumber(args.getOrNull(0))) },
            "ceil" to nativeFn("ceil") { args -> ceil(toNumber(args.getOrNull(0))) },
            "round" to nativeFn("round") { args -> round(toNumber(args.getOrNull(0))) },
            "abs" to nativeFn("abs") { args -> abs(toNumber(args.getOrNull(0))) },
            "sqrt" to nativeFn("sqrt") { args -> sqrt(toNumber(args.getOrNull(0))) },
            "pow" to nativeFn("pow") { args -> toNumber(args.getOrNull(0)).pow(toNumber(args.getOrNull(1))) },
            "log" to nativeFn("log") { args -> ln(toNumber(args.getOrNull(0))) },
            "sin" to nativeFn("sin") { args -> sin(toNumber(args.getOrNull(0))) },
            "cos" to nativeFn("cos") { args -> cos(toNumber(args.getOrNull(0))) },
            "tan" to nativeFn("tan") { args -> tan(toNumber(args.getOrNull(0))) },
            "max" to nativeFn("max") { args -> args.maxOfOrNull { toNumber(it) } ?: Double.NEGATIVE_INFINITY },
            "min" to nativeFn("min") { args -> args.minOfOrNull { toNumber(it) } ?: Double.POSITIVE_INFINITY },
            "random" to nativeFn("random") { _ -> Random.nextDouble() },
            "trunc" to nativeFn("trunc") { args -> truncate(toNumber(args.getOrNull(0))) },
            "log2" to nativeFn("log2") { args -> log2(toNumber(args.getOrNull(0))) },
            "log10" to nativeFn("log10") { args -> log10(toNumber(args.getOrNull(0))) },
        ))
        globalScope.define("Math", mathObj)

        // For String.fromCharCode
        val stringObj = JsObject(mutableMapOf(
            "fromCharCode" to nativeFn("fromCharCode") { args ->
                checkJsNativeSize(args.size.toLong(), "fromCharCode")
                args.joinToString("") { toNumber(it).toInt().toChar().toString() }
            }
        ))
        globalScope.define("String", stringObj)

        globalScope.define("parseInt", nativeFn("parseInt") { args ->
            val s = toJsString(args.getOrNull(0)).trim()
            var i = 0
            var negative = false
            if (i < s.length && (s[i] == '+' || s[i] == '-')) {
                negative = s[i] == '-'
                i++
            }
            var radix = args.getOrNull(1)?.let { toNumber(it).toInt() } ?: 0
            if (radix != 0 && (radix < 2 || radix > 36)) {
                Double.NaN
            } else {
                val stripHexPrefix = radix == 0 || radix == 16
                if (radix == 0) radix = 10
                if (stripHexPrefix && i + 1 < s.length && s[i] == '0' && (s[i + 1] == 'x' || s[i + 1] == 'X')) {
                    radix = 16
                    i += 2
                }
                val start = i
                while (i < s.length && digitValue(s[i], radix) != -1) i++
                if (i == start) {
                    Double.NaN
                } else {
                    var value = 0.0
                    for (idx in start until i) value = value * radix + digitValue(s[idx], radix)
                    if (negative) -value else value
                }
            }
        })
        // Audit-16 #7: JS parseFloat parses the longest
        // numeric PREFIX ("12.5abc" -> 12.5, "0x10" -> 0);
        // it used to convert the whole string, yielding NaN.
        globalScope.define("parseFloat", nativeFn("parseFloat") { args ->
            parseFloatPrefix(toJsString(args.getOrNull(0)))
        })
        globalScope.define("isNaN", nativeFn("isNaN") { args -> toNumber(args.getOrNull(0)).isNaN() })
        globalScope.define("isFinite", nativeFn("isFinite") { args -> toNumber(args.getOrNull(0)).isFinite() })
        // Audit-25 #4: encoding expands (up to 3x), so the
        // result is capped like any other built string; the
        // allocation before the check is bounded by the
        // already-capped input.
        fun cappedUrlResult(s: String): String {
            checkJsNativeSize(s.length.toLong(), "url codec")
            return s
        }
        globalScope.define("decodeURIComponent", nativeFn("decodeURIComponent") { args -> cappedUrlResult(toJsString(args.getOrNull(0)).decodeUrl()) })
        globalScope.define("encodeURIComponent", nativeFn("encodeURIComponent") { args -> cappedUrlResult(toJsString(args.getOrNull(0)).encodeUrl()) })
        globalScope.define("escape", nativeFn("escape") { args -> cappedUrlResult(toJsString(args.getOrNull(0)).encodeUrl()) })
        globalScope.define("unescape", nativeFn("unescape") { args -> cappedUrlResult(toJsString(args.getOrNull(0)).decodeUrl()) })
        // Nested eval() reuses the current budget rather than resetting it, otherwise a
        // script could keep itself alive forever via `while(true){ eval("1") }`.
        globalScope.define("eval", evalNativeFn)
        globalScope.define("undefined", Unit)
        globalScope.define("NaN", Double.NaN)
        globalScope.define("Infinity", Double.POSITIVE_INFINITY)

        globalScope.define("Array", nativeFn("Array") { args ->
            if (args.size == 1 && args[0] is Double) {
                val n = (args[0] as Double).toInt().coerceIn(0, JS_MAX_NATIVE_SIZE)
                chargeJsAllocation(n.toLong())
                JsList(MutableList(n) { Unit })
            }
            else JsList(args.toMutableList())
        })

        globalScope.define("Object", NativeFn({ args ->
            // Object() called as a function, wrap primitive or return object as-is
            when (val v = args.getOrNull(0)) {
                null, is Unit -> JsObject()
                is JsObject -> v
                is JsList -> v
                else -> JsObject()
            }
        }, "Object", mutableMapOf(
            "keys" to nativeFn("keys") { args ->
                when (val o = args.getOrNull(0)) {
                    is JsObject -> JsList(o.props.keys.map { it as Any? }.toMutableList())
                    else -> JsList()
                }
            },
            "values" to nativeFn("values") { args ->
                when (val o = args.getOrNull(0)) {
                    is JsObject -> JsList(o.props.values.toMutableList())
                    else -> JsList()
                }
            }
        )))

        globalScope.define("Function", nativeFn("Function") { _ -> nativeFn("anonymous") { Unit } })
        globalScope.define("Number", nativeFn("Number") { args -> toNumber(args.getOrNull(0)) })
        globalScope.define("Boolean", nativeFn("Boolean") { args -> toBoolean(args.getOrNull(0)) })

        // Audit-23 #20: JSON.parse/stringify.
        val jsonObj = JsObject(mutableMapOf(
            "parse" to nativeFn("parse") { args ->
                val src = toJsString(args.getOrNull(0))
                chargeJsAllocation(src.length.toLong())
                parseJsonValue(src)
            },
            "stringify" to nativeFn("stringify") { args ->
                stringifyJsonValue(args.getOrNull(0)) ?: Unit
            },
        ))
        globalScope.define("JSON", jsonObj)

        // console.log (no-op for silence, but avoids errors)
        val consoleObj = JsObject(mutableMapOf(
            "log" to nativeFn("log") { _ -> Unit },
            "error" to nativeFn("error") { _ -> Unit },
            "warn" to nativeFn("warn") { _ -> Unit },
        ))
        globalScope.define("console", consoleObj)
    }

    private fun nativeFn(name: String, fn: (List<Any?>) -> Any?): Any? = NativeFn(fn, name)

    fun eval(code: String): Any? {
        // Audit-28 (Sedang): one interpreter (one
        // JsContext) evaluated from two threads raced the
        // instruction count, deadline and scope. Serialize
        // evals of the same context; distinct contexts
        // still run in parallel, each with its own
        // thread-local allocation budget. The monitor is
        // re-entrant, so a host callback re-entering eval
        // on the same thread cannot deadlock itself.
        return synchronized(this) {
            instructionCount = 0
            startMark = TimeSource.Monotonic.markNow()
            // Audit-27 #2 / Audit-28: fresh cumulative
            // budget per top-level eval; save/restore so a
            // re-entrant eval does not reset (or inherit)
            // the outer script's total.
            val state = jsAllocationState.get()
            val outerAllocation = state?.get(0) ?: 0L
            if (state != null) {
                state[0] = 0L
                state[1]++
            }
            try {
                evalInternal(code)
            } finally {
                if (state != null) {
                    state[1]--
                    state[0] = outerAllocation
                }
            }
        }
    }

    /**
     * Runs [code] against the current budget, without resetting
     * it. [scope] is the global scope except for a direct eval,
     * which inherits the caller's scope (Audit-25 #30).
     */
    private fun evalInternal(code: String, scope: Scope = globalScope): Any? {
        return try {
            val lexer = Lexer(code)
            val parser = Parser(lexer)
            val stmts = parser.parseProgram()
            var last: Any? = Unit
            for (stmt in stmts) last = execNode(stmt, scope)
            last
        } catch (r: ReturnSignal) {
            r.value
        } catch (e: JsCancellationException) {
            // CancellationException must never be swallowed. It signals that the
            // enclosing coroutine has been cancelled and must propagate so that the
            // coroutine can clean up correctly.
            throw e
        } catch (e: StackOverflowError) {
            // Audit-27 #1: depth caps should trip first, but
            // a stack overflow from script structure must
            // degrade to an empty result, never crash the
            // caller. Other Errors (OOM etc.) still escape.
            logError(e)
            Unit
        } catch (e: Error) { throw e } catch (t: Throwable) {
            logError(t)
            Unit
        }
    }

    /**
     * Called on every statement execution. Throws [JsExecutionLimitExceeded] once the
     * script has used up its time or instruction budget, or the enclosing [CoroutineScope]
     * has been cancelled. This is what lets something like `evalJs("while(true){}")`
     * return instead of burning the CPU forever.
     *
     * [JsExecutionLimitExceeded] extends [Throwable] rather than [Exception], so a JS
     * script cannot catch it with its own try/catch block (the [TryCatch] handler in
     * [execNode] only catches [Exception]).
     */
    private fun checkBudget() {
        instructionCount++
        if (instructionCount >= maxInstructions) {
            throw JsExecutionLimitExceeded("script exceeded max instruction count of $maxInstructions")
        }
        if (scope != null && !scope.isActive) {
            throw JsCancellationException("script cancelled: coroutine scope is no longer active")
        }
        // Only sample the clock every 1024 ticks. Calling elapsedNow() on every single
        // statement would add measurable overhead to normal (non-runaway) scripts.
        if (instructionCount and 0x3FFL == 0L && startMark.elapsedNow() >= maxExecutionTime) {
            throw JsExecutionLimitExceeded("script exceeded max execution time of $maxExecutionTime")
        }
    }

    // Audit-28 (Sedang): native scans (array/string
    // includes/indexOf, sort) ran inside one statement
    // with no tick, so a loop over a 1M-element list or
    // 1M-char string burned CPU far past the eval budget
    // before any check fired. Charge work proportional
    // to the scan and check the deadline at chunk
    // boundaries.
    private fun tickBudget(units: Long) {
        if (units <= 0) return
        instructionCount += units
        if (instructionCount >= maxInstructions) {
            throw JsExecutionLimitExceeded("script exceeded max instruction count of $maxInstructions")
        }
        if (scope != null && !scope.isActive) {
            throw JsCancellationException("script cancelled: coroutine scope is no longer active")
        }
        if (startMark.elapsedNow() >= maxExecutionTime) {
            throw JsExecutionLimitExceeded("script exceeded max execution time of $maxExecutionTime")
        }
    }

    private fun tickStringScan(haystackLength: Int, needleLength: Int) {
        tickBudget(
            haystackLength.toLong() / 1024 +
                needleLength.toLong() / 1024 + 1
        )
    }

    fun getVar(name: String): Any? = globalScope.get(name).let { if (it is Unit) null else it }
    fun setVar(name: String, value: Any?) = globalScope.define(name, value)

    private fun execNode(node: Node, scope: Scope): Any? {
        checkBudget()
        return when (node) {
            is VarDecl -> {
                // Audit-19 #2: JS `var` is function-scoped —
                // a declaration inside a block or loop used to
                // vanish with the block's child scope. Define
                // in the function scope; the initializer still
                // evaluates in the current scope. (This
                // interpreter parses let/const to the same
                // node; they share the treatment.)
                val target = scope.functionScope()
                for ((name, init) in node.decls) {
                    // Audit-20 #2: a declaration WITHOUT an
                    // initializer is a no-op over an existing
                    // binding in JS — the Audit-19 #2 form
                    // defined null and clobbered parameters
                    // (`function f(a){ var a; }` lost the
                    // argument). Only a fresh binding starts
                    // out undefined.
                    if (init != null) target.define(name, evalExpr(init, scope))
                    else if (!target.vars.containsKey(name)) target.define(name, Unit)
                }
                Unit
            }
            is ExprStmt -> evalExpr(node.expr, scope)
            is BlockStmt -> {
                val inner = Scope(scope)
                var last: Any? = Unit
                for (s in node.stmts) last = execNode(s, inner)
                last
            }
            // Audit-25 #29: bare `return` is undefined, not null.
            is ReturnStmt -> throw ReturnSignal(if (node.expr == null) Unit else evalExpr(node.expr, scope))
            is IfStmt -> {
                if (toBoolean(evalExpr(node.test, scope))) execNode(node.cons, scope)
                else node.alt?.let { execNode(it, scope) }
            }
            is SwitchStmt -> {
                // Audit-23 #18: strict-equality match, then
                // fall through until break/return/throw.
                val value = evalExpr(node.discriminant, scope)
                var start = node.cases.indexOfFirst { (test, _) ->
                    test != null && strictEq(value, evalExpr(test, scope))
                }
                if (start < 0) {
                    start = node.cases.indexOfFirst { it.first == null }
                }
                if (start >= 0) {
                    val inner = Scope(scope)
                    try {
                        for (i in start until node.cases.size) {
                            for (s in node.cases[i].second) {
                                execNode(s, inner)
                            }
                        }
                    } catch (_: BreakSignal) {
                    }
                }
                Unit
            }
            is WhileStmt -> {
                try {
                    while (toBoolean(evalExpr(node.test, scope))) {
                        try { execNode(node.body, scope) } catch (_: ContinueSignal) {}
                    }
                } catch (_: BreakSignal) {}
                Unit
            }
            is ForStmt -> {
                val inner = Scope(scope)
                node.init?.let { execNode(it, inner) }
                try {
                    while (node.test == null || toBoolean(evalExpr(node.test, inner))) {
                        try { execNode(node.body, inner) } catch (_: ContinueSignal) {}
                        node.update?.let { evalExpr(it, inner) }
                    }
                } catch (_: BreakSignal) {}
                Unit
            }
            is ForInStmt -> {
                val obj = evalExpr(node.obj, scope)
                val inner = Scope(scope)
                // Audit-20 #2: the loop variable is a `var`
                // declaration — define it in the function
                // scope so it survives the loop, like the
                // classic-for variable now does. The body
                // still runs in the loop scope and resolves
                // it through the parent chain.
                val loopVarScope = scope.functionScope()
                try {
                    // Audit-21 #1: the undeclared form
                    // (`for (k in obj)`) ASSIGNS to the
                    // existing binding (or a sloppy global)
                    // instead of defining a loop variable.
                    fun bindKey(key: String) {
                        bindLoopTarget(node.target, key, node.declared, loopVarScope, scope)
                    }
                    when (obj) {
                        // Audit-22 #1: snapshot the keys like
                        // for-of snapshots elements — iterating
                        // the live key set threw
                        // ConcurrentModificationException (only
                        // BreakSignal is caught) when the body
                        // added a property to the same object,
                        // killing the whole eval.
                        is JsObject -> for (key in obj.props.keys.toList()) {
                            bindKey(key)
                            try { execNode(node.body, inner) } catch (_: ContinueSignal) {}
                        }
                        is JsList -> for (i in obj.elements.indices) {
                            // Audit-17 #5: JS binds for-in
                            // keys as STRINGS, even for arrays
                            // (the object branch above already
                            // did); a Double key made
                            // k === "0" never true.
                            bindKey(i.toString())
                            try { execNode(node.body, inner) } catch (_: ContinueSignal) {}
                        }
                        else -> {}
                    }
                } catch (_: BreakSignal) {}
                Unit
            }
            is ForOfStmt -> {
                // Audit-21 #2: iterate VALUES (arrays and
                // strings); anything else is not iterable
                // here and the body is skipped, mirroring
                // for-in over a non-object. The declared
                // form defines in the function scope like
                // for-in (Audit-20 #2); the bare form
                // assigns. The element list is snapshotted
                // so the body may mutate the source.
                val obj = evalExpr(node.obj, scope)
                val inner = Scope(scope)
                val loopVarScope = scope.functionScope()
                fun bindValue(v: Any?) {
                    bindLoopTarget(node.target, v, node.declared, loopVarScope, scope)
                }
                try {
                    when (obj) {
                        is JsList -> for (el in obj.elements.toList()) {
                            bindValue(el)
                            try { execNode(node.body, inner) } catch (_: ContinueSignal) {}
                        }
                        is CharSequence -> for (ch in obj) {
                            bindValue(ch.toString())
                            try { execNode(node.body, inner) } catch (_: ContinueSignal) {}
                        }
                        else -> {}
                    }
                } catch (_: BreakSignal) {}
                Unit
            }
            is TryCatch -> {
                // Audit-25 #28: JS completion semantics. The old
                // form swallowed a throw when there was no catch
                // clause (try/finally ate it), swallowed runtime
                // errors without ever running the catch clause,
                // and let a `return` in finally override a host
                // abort. Now: no catch clause = rethrow after
                // finally; runtime errors reach catch as an
                // Error object; return/throw/break/continue from
                // try or catch pass through finally, and an
                // abrupt finally overrides them (Kotlin's own
                // try/finally gives exactly that) — except a
                // host abort (cancellation / budget), which
                // finally must not override or even run past.
                var hostPending: Throwable? = null
                fun runCatch(value: Any?) {
                    val inner = Scope(scope)
                    if (node.catchParam != null) inner.define(node.catchParam, value)
                    if (node.catchPattern != null) {
                        bindLoopTarget(node.catchPattern, value, true, inner, inner)
                    }
                    try {
                        for (s in node.catchBody.orEmpty()) execNode(s, inner)
                    } catch (e: JsCancellationException) {
                        hostPending = e; throw e
                    } catch (e: JsExecutionLimitExceeded) {
                        hostPending = e; throw e
                    }
                }
                try {
                    try {
                        for (s in node.body) execNode(s, scope)
                    } catch (ts: ThrowSignal) {
                        if (node.catchBody == null) throw ts
                        runCatch(ts.value)
                    } catch (e: JsCancellationException) {
                        hostPending = e; throw e
                    } catch (e: JsExecutionLimitExceeded) {
                        hostPending = e; throw e
                    } catch (e: Exception) {
                        if (node.catchBody == null) throw e
                        runCatch(
                            JsObject(
                                mutableMapOf(
                                    "name" to "Error",
                                    "message" to (e.message ?: "")
                                )
                            )
                        )
                    }
                } finally {
                    if (hostPending == null) {
                        node.finallyBody?.forEach { execNode(it, scope) }
                    }
                }
                Unit
            }
            is ThrowStmt -> throw ThrowSignal(evalExpr(node.expr, scope))
            is BreakStmt -> throw BreakSignal
            is ContinueStmt -> throw ContinueSignal
            else -> evalExpr(node, scope)
        }
    }

    private fun bindLoopTarget(
        target: Node,
        value: Any?,
        declared: Boolean,
        loopVarScope: Scope,
        scope: Scope
    ) {
        when (target) {
            is Ident ->
                if (declared) loopVarScope.define(target.name, value)
                else scope.set(target.name, value)
            is MemberExpr -> assignTo(target, value, scope)
            is DestructPattern -> {
                val namedKeys = target.entries.filter { !it.rest }.map { it.key }.toSet()
                for (entry in target.entries) {
                    var extracted: Any? = if (entry.rest) {
                        when (value) {
                            is JsObject -> JsObject(
                                value.props.filterKeys { it !in namedKeys }.toMutableMap()
                            )
                            is JsList -> JsList(
                                value.elements.drop(entry.key.toIntOrNull() ?: 0).toMutableList()
                            )
                            is String -> {
                                checkJsNativeSize(value.length.toLong(), "rest destructuring")
                                JsList(
                                    value.drop(entry.key.toIntOrNull() ?: 0)
                                        .map { it.toString() as Any? }.toMutableList()
                                )
                            }
                            else -> if (target.isArray) JsList() else JsObject()
                        }
                    } else when (value) {
                        // containsKey: explicit null is not undefined.
                        is JsObject -> if (value.props.containsKey(entry.key))
                            value.props[entry.key] else Unit
                        is JsList, is String -> getMember(value, entry.key)
                        else -> Unit
                    }
                    if (extracted is Unit && entry.default != null)
                        extracted = evalExpr(entry.default, scope)
                    bindLoopTarget(entry.target, extracted, declared, loopVarScope, scope)
                }
            }
            else -> {}
        }
    }

    private fun evalExpr(node: Node, scope: Scope): Any? {
        // Audit-27 #1: flat operator/member chains build a
        // left-deep AST without parser recursion, so the
        // evaluator needs its own depth budget.
        if (++evalExprDepth > JS_MAX_EVAL_EXPR_DEPTH) {
            evalExprDepth--
            throw JsExecutionLimitExceeded(
                "expression nesting exceeds $JS_MAX_EVAL_EXPR_DEPTH"
            )
        }
        try {
            return evalExprInner(node, scope)
        } finally {
            evalExprDepth--
        }
    }

    private fun evalExprInner(node: Node, scope: Scope): Any? = when (node) {
        is NumLit -> node.v
        is StrLit -> node.v
        is TemplateExpr -> cappedJoin(node.parts.map { toJsString(evalExpr(it, scope)) }, "")
        is BoolLit -> node.v
        NullLit -> null
        UndefinedLit -> Unit
        is Ident -> scope.get(node.name)
        is ArrayLit -> {
            val out = mutableListOf<Any?>()
            for (elem in node.elems) {
                if (elem is SpreadExpr) {
                    when (val v = evalExpr(elem.expr, scope)) {
                        is JsList -> {
                            checkJsNativeSize(
                                out.size.toLong() + v.elements.size, "array spread",
                                v.elements.size.toLong()
                            )
                            out.addAll(v.elements)
                        }
                        is String -> {
                            checkJsNativeSize(
                                out.size.toLong() + v.length, "array spread",
                                v.length.toLong()
                            )
                            v.forEach { out.add(it.toString()) }
                        }
                        else -> {}
                    }
                } else {
                    out.add(evalExpr(elem, scope))
                }
            }
            JsList(out)
        }
        is ObjLit -> {
            val props = mutableMapOf<String, Any?>()
            for ((keyNode, valueNode) in node.pairs) {
                if (keyNode == null) {
                    when (val v = evalExpr(valueNode, scope)) {
                        is JsObject -> {
                            checkJsNativeSize(
                                props.size.toLong() + v.props.size, "object spread",
                                v.props.size.toLong()
                            )
                            props.putAll(v.props)
                        }
                        is JsList -> {
                            checkJsNativeSize(
                                props.size.toLong() + v.elements.size, "object spread",
                                v.elements.size.toLong()
                            )
                            v.elements.forEachIndexed { i, e ->
                                props[i.toString()] = e
                            }
                        }
                        else -> {}
                    }
                } else {
                    val key = toJsString(evalExpr(keyNode, scope))
                    props[key] = if (valueNode is GetterExpr) {
                        callAny(evalExpr(valueNode.fn, scope), emptyList(), null)
                    } else {
                        evalExpr(valueNode, scope)
                    }
                }
            }
            JsObject(props)
        }
        is FuncExpr -> {
            // Audit-21 #6: a named function EXPRESSION's name
            // is bound only inside its own body in JS. Defining
            // it here leaked it into the enclosing scope
            // (`typeof g` was "function" after
            // `var f = function g(){}`). Declarations are
            // rewritten to VarDecl by the parser, so they keep
            // their binding from there; the in-body binding is
            // installed at call time in callAny.
            JsFunction(node.name, node.params, node.body, scope, node.restParam, node.bindName, node.arrow)
        }
        is SeqExpr -> node.exprs.fold(Unit as Any?) { _, e -> evalExpr(e, scope) }
        is TypeofExpr -> {
            val v = try { evalExpr(node.expr, scope) } catch (_: Exception) { Unit }
            when (v) {
                is Unit -> "undefined"
                null -> "object"
                is Double -> "number"
                is Boolean -> "boolean"
                is String -> "string"
                is JsFunction, is NativeFn -> "function"
                else -> "object"
            }
        }
        is UnaryExpr -> evalUnary(node, scope)
        is BinExpr -> evalBinary(node, scope)
        is AssignExpr -> evalAssign(node, scope)
        is CondExpr -> if (toBoolean(evalExpr(node.test, scope))) evalExpr(node.cons, scope) else evalExpr(node.alt, scope)
        is NullishExpr -> {
            val l = evalExpr(node.left, scope)
            if (l == null || l is Unit) evalExpr(node.right, scope) else l
        }
        is MemberExpr -> evalMember(node, scope)
        is CallExpr -> evalCall(node, scope)
        is NewExpr -> evalNew(node, scope)
        else -> Unit
    }

    // Audit-24 #36: a member target's object+key evaluate
    // ONCE per assignment — a[i++] ||= 5 used to read a[0]
    // then write a[1] (and i ended at 2).
    private class Ref(val get: () -> Any?, val set: (Any?) -> Unit)

    private fun refOf(target: Node, scope: Scope): Ref =
        if (target is MemberExpr) {
            val obj = evalExpr(target.obj, scope)
            val key = propKey(target.prop, target.computed, scope)
            Ref({ getMember(obj, key) }, { v -> assignMember(obj, key, v) })
        } else {
            Ref({ evalExpr(target, scope) }, { v -> assignTo(target, v, scope) })
        }

    private fun assignMember(obj: Any?, key: String, value: Any?) {
        // Audit-25 #4: generated property names grow these maps
        // one entry per statement; cap new keys like any list.
        fun putCapped(props: MutableMap<String, Any?>) {
            if (!props.containsKey(key)) {
                checkJsNativeSize(props.size.toLong() + 1, "object", 1)
            }
            props[key] = value
        }
        when (obj) {
            is JsObject -> {
                if (key == "__proto__") {
                    obj.proto = value as? JsObject
                } else putCapped(obj.props)
            }
            is JsFunction -> putCapped(obj.props)
            is JsList -> {
                val idx = key.toIntOrNull()?.takeIf { it.toString() == key }
                if (idx != null) obj[idx] = value
                else if (key == "length") obj.length = toNumber(value).toInt()
                else putCapped(obj.props)
            }
            is NativeFn -> putCapped(obj.props)
            else -> {}
        }
    }

    private fun evalUnary(node: UnaryExpr, scope: Scope): Any? {
        if (node.op == "++" || node.op == "--") {
            val delta = if (node.op == "++") 1.0 else -1.0
            val ref = refOf(node.expr, scope)
            val old = toNumber(ref.get())
            val newVal = old + delta
            ref.set(newVal)
            return if (node.prefix) newVal else old
        }
        // Audit-25 #40: delete removes the own property (an
        // array element becomes a hole); deleting a declared
        // variable fails, anything else succeeds.
        if (node.op == "delete") {
            return when (val target = node.expr) {
                is MemberExpr -> {
                    val obj = evalExpr(target.obj, scope)
                    val key = propKey(target.prop, target.computed, scope)
                    when (obj) {
                        is JsObject -> {
                            if (key == "__proto__") obj.proto = null
                            else obj.props.remove(key)
                            true
                        }
                        is JsList -> {
                            val idx = key.toIntOrNull()
                                ?.takeIf { it.toString() == key }
                            when {
                                key == "length" -> false
                                idx != null && idx >= 0 -> {
                                    if (idx < obj.elements.size) {
                                        obj.elements[idx] = Unit
                                    }
                                    true
                                }
                                idx != null -> {
                                    obj.negProps.remove(idx); true
                                }
                                else -> {
                                    obj.props.remove(key); true
                                }
                            }
                        }
                        is JsFunction -> {
                            if (key == "prototype") false
                            else {
                                obj.props.remove(key); true
                            }
                        }
                        is NativeFn -> {
                            if (key == "prototype") false
                            else {
                                obj.props.remove(key); true
                            }
                        }
                        else -> true
                    }
                }
                is Ident -> !scope.contains(target.name)
                else -> {
                    evalExpr(target, scope)
                    true
                }
            }
        }
        val v = evalExpr(node.expr, scope)
        return when (node.op) {
            "-" -> -toNumber(v)
            "+" -> toNumber(v)
            "!" -> !toBoolean(v)
            "~" -> toInt32(v).inv().toDouble()
            else -> Unit
        }
    }

    private fun evalBinary(node: BinExpr, scope: Scope): Any? {
        // Short-circuit
        if (node.op == "&&") {
            val l = evalExpr(node.left, scope)
            return if (!toBoolean(l)) l else evalExpr(node.right, scope)
        }
        if (node.op == "||") {
            val l = evalExpr(node.left, scope)
            return if (toBoolean(l)) l else evalExpr(node.right, scope)
        }
        val l = evalExpr(node.left, scope)
        val r = evalExpr(node.right, scope)
        return when (node.op) {
            "+" -> {
                val lp = if (l is JsList || l is JsObject || l is NativeFn || l is JsFunction) toJsString(l) else l
                val rp = if (r is JsList || r is JsObject || r is NativeFn || r is JsFunction) toJsString(r) else r
                if (lp is String || rp is String) cappedConcat(toJsString(lp), toJsString(rp))
                else toNumber(lp) + toNumber(rp)
            }
            "-" -> toNumber(l) - toNumber(r)
            "*" -> toNumber(l) * toNumber(r)
            "/" -> toNumber(l) / toNumber(r)
            "%" -> toNumber(l) % toNumber(r)
            "**" -> toNumber(l).pow(toNumber(r))
            // Audit-16 #6: in JS two strings compare
            // lexicographically ("10" < "9" is true);
            // only mixed/non-string operands go numeric.
            // Audit-19 #10: ToPrimitive first — two arrays
            // become their joined strings and compare
            // lexicographically too ([5] < [10] is false).
            "<" -> {
                val lp = if (l is JsList || l is JsObject || l is NativeFn || l is JsFunction) toJsString(l) else l
                val rp = if (r is JsList || r is JsObject || r is NativeFn || r is JsFunction) toJsString(r) else r
                if (lp is String && rp is String) lp < rp else toNumber(lp) < toNumber(rp)
            }
            "<=" -> {
                val lp = if (l is JsList || l is JsObject || l is NativeFn || l is JsFunction) toJsString(l) else l
                val rp = if (r is JsList || r is JsObject || r is NativeFn || r is JsFunction) toJsString(r) else r
                if (lp is String && rp is String) lp <= rp else toNumber(lp) <= toNumber(rp)
            }
            ">" -> {
                val lp = if (l is JsList || l is JsObject || l is NativeFn || l is JsFunction) toJsString(l) else l
                val rp = if (r is JsList || r is JsObject || r is NativeFn || r is JsFunction) toJsString(r) else r
                if (lp is String && rp is String) lp > rp else toNumber(lp) > toNumber(rp)
            }
            ">=" -> {
                val lp = if (l is JsList || l is JsObject || l is NativeFn || l is JsFunction) toJsString(l) else l
                val rp = if (r is JsList || r is JsObject || r is NativeFn || r is JsFunction) toJsString(r) else r
                if (lp is String && rp is String) lp >= rp else toNumber(lp) >= toNumber(rp)
            }
            "==" -> looseEq(l, r)
            "!=" -> !looseEq(l, r)
            "===" -> strictEq(l, r)
            "!==" -> !strictEq(l, r)
            "&" -> (toInt32(l) and toInt32(r)).toDouble()
            "|" -> (toInt32(l) or toInt32(r)).toDouble()
            "^" -> (toInt32(l) xor toInt32(r)).toDouble()
            "<<" -> (toInt32(l) shl (toUint32(r) and 31L).toInt()).toDouble()
            ">>" -> (toInt32(l) shr (toUint32(r) and 31L).toInt()).toDouble()
            ">>>" -> (toUint32(l) ushr (toUint32(r) and 31L).toInt()).toDouble()
            "instanceof" -> when (r) {
                is NativeFn -> when (r.name) {
                    "Array" -> l is JsList
                    "Object" -> l is JsObject || l is JsList
                    "Function" -> l is JsFunction || l is NativeFn
                    "String" -> l is String
                    "Number" -> l is Double
                    "Boolean" -> l is Boolean
                    else -> false
                }
                is JsFunction -> {
                    // Audit-25 #30: instanceof checks the
                    // CURRENT Foo.prototype against the
                    // instance's captured prototype chain.
                    val protoObj = getMember(r, "prototype")
                    var p = (l as? JsObject)?.proto
                    var found = false
                    // Audit-26 #1: __proto__ is script-writable, so
                    // a cycle (a.__proto__=b; b.__proto__=a) made
                    // every chain walk hang past the eval budget
                    // (no tick inside). Visited set + tick.
                    val seen = mutableSetOf<JsObject>()
                    while (p != null && !found && seen.add(p)) {
                        checkBudget()
                        if (p === protoObj) found = true else p = p.proto
                    }
                    found
                }
                else -> false
            }
            "in" -> when (r) {
                is JsObject -> {
                    val key = toJsString(l)
                    var p: JsObject? = r
                    var found = key == "__proto__"
                    val seen = mutableSetOf<JsObject>() // Audit-26 #1
                    while (p != null && !found && seen.add(p)) {
                        checkBudget()
                        if (key in p.props) found = true else p = p.proto
                    }
                    found
                }
                is JsFunction -> toJsString(l) in r.props ||
                    toJsString(l) in setOf(
                        "name", "length", "prototype", "bind", "call", "apply"
                    )
                is NativeFn -> toJsString(l) in r.props ||
                    toJsString(l) in setOf(
                        "name", "length", "prototype", "bind", "call", "apply"
                    )
                // Audit-24 #35: only canonical index strings are
                // indices — "foo"/"01"/"1.5"/true/null used to
                // coerce to 0 and report present.
                is JsList -> {
                    val key = toJsString(l)
                    val idx = key.toIntOrNull()
                    when {
                        key == "length" -> true
                        idx != null && idx.toString() == key ->
                            idx in r.elements.indices || r.negProps.containsKey(idx)
                        else -> r.props.containsKey(key) || getMember(r, key) !is Unit
                    }
                }
                else -> false
            }
            else -> Unit
        }
    }

    private fun evalAssign(node: AssignExpr, scope: Scope): Any? {
        // Audit-22 #6: logical assignment — right side only
        // evaluates (and assignment only happens) when the
        // current value requires it.
        if (node.op == "??=" || node.op == "&&=" || node.op == "||=") {
            val ref = refOf(node.left, scope)
            val left = ref.get()
            val shouldAssign = when (node.op) {
                "??=" -> left == null || left is Unit
                "&&=" -> toBoolean(left)
                else -> !toBoolean(left)
            }
            if (!shouldAssign) return left
            val value = evalExpr(node.right, scope)
            ref.set(value)
            return value
        }
        if (node.op == "=") {
            val ref = refOf(node.left, scope)
            val value = evalExpr(node.right, scope)
            ref.set(value)
            return value
        }
        val ref = refOf(node.left, scope)
        val left = ref.get()
        val right = evalExpr(node.right, scope)
        val value = run {
            when (node.op) {
                // Audit-18 #6: same ToPrimitive rule as
                // binary + — arrays/objects stringify first,
                // so [1,2] += 3 is "1,23", not NaN.
                "+=" -> {
                    val lp = if (left is JsList || left is JsObject || left is NativeFn || left is JsFunction) toJsString(left) else left
                    val rp = if (right is JsList || right is JsObject || right is NativeFn || right is JsFunction) toJsString(right) else right
                    if (lp is String || rp is String) cappedConcat(toJsString(lp), toJsString(rp))
                    else toNumber(lp) + toNumber(rp)
                }
                "-=" -> toNumber(left) - toNumber(right)
                "*=" -> toNumber(left) * toNumber(right)
                "/=" -> toNumber(left) / toNumber(right)
                "%=" -> toNumber(left) % toNumber(right)
                "**=" -> toNumber(left).pow(toNumber(right))
                // Audit-19 #3: compound bitwise/shift
                // assignment — the lexer did not even know
                // these tokens, so any script using one
                // failed to evaluate at all. Same ToInt32
                // semantics as the binary operators.
                "&=" -> (toInt32(left) and toInt32(right)).toDouble()
                "|=" -> (toInt32(left) or toInt32(right)).toDouble()
                "^=" -> (toInt32(left) xor toInt32(right)).toDouble()
                "<<=" -> (toInt32(left) shl (toUint32(right) and 31L).toInt()).toDouble()
                ">>=" -> (toInt32(left) shr (toUint32(right) and 31L).toInt()).toDouble()
                ">>>=" -> (toUint32(left) ushr (toUint32(right) and 31L).toInt()).toDouble()
                else -> right
            }
        }
        ref.set(value)
        return value
    }

    private fun assignTo(target: Node, value: Any?, scope: Scope) {
        when (target) {
            is Ident -> scope.set(target.name, value)
            is MemberExpr -> {
                val obj = evalExpr(target.obj, scope)
                val key = propKey(target.prop, target.computed, scope)
                assignMember(obj, key, value)
            }
            // Anything else (e.g. `true++` or `5 = 3`) is not a valid assignment target in
            // JS. This would be a SyntaxError/ReferenceError there, so we fail the same way
            // here rather than silently doing nothing.
            else -> throw RuntimeException("Invalid assignment target: $target")
        }
    }

    /** Resolves a MemberExpr property node to its string key without unsafe casts. */
    private fun propKey(prop: Node, computed: Boolean, scope: Scope): String =
        if (computed) toJsString(evalExpr(prop, scope))
        else (prop as? StrLit)?.v ?: toJsString(evalExpr(prop, scope))

    private fun evalMember(node: MemberExpr, scope: Scope): Any? {
        val obj = evalExpr(node.obj, scope)
        if (node.optional && (obj == null || obj is Unit)) return Unit
        val key = propKey(node.prop, node.computed, scope)
        return getMember(obj, key)
    }

    private fun getMember(obj: Any?, key: String): Any? = when (obj) {
        // Audit-24 #36: Function.prototype bind/call/apply.
        is JsFunction, is NativeFn -> when (key) {
            "bind" -> nativeFn("bind") { args ->
                nativeFn("bound") { a2 ->
                    checkJsNativeSize(
                        maxOf(0, args.size - 1).toLong() + a2.size, "bound args"
                    )
                    callAny(obj, args.drop(1) + a2, args.getOrNull(0))
                }
            }
            "call" -> nativeFn("call") { args ->
                callAny(obj, args.drop(1), args.getOrNull(0))
            }
            "apply" -> nativeFn("apply") { args ->
                val list = when (val a = args.getOrNull(1)) {
                    is JsList -> a.elements.toList()
                    is JsObject -> (0 until toNumber(a.props["length"]).toInt()
                        .coerceIn(0, JS_MAX_NATIVE_SIZE))
                        .map { a.props[it.toString()] ?: Unit }
                    else -> emptyList()
                }
                callAny(obj, list, args.getOrNull(0))
            }
            "name" -> if (obj is JsFunction) obj.name ?: "" else (obj as NativeFn).name
            "length" -> if (obj is JsFunction) obj.params.size.toDouble() else 0.0
            // Audit-25 #30: Foo.prototype is a real object,
            // created on first access with its constructor
            // back-reference; assigning it replaces it, and
            // assigning Foo.prototype.bar mutates it.
            "prototype" -> {
                val props = if (obj is JsFunction) obj.props else (obj as NativeFn).props
                if (!props.containsKey(key)) {
                    props[key] = JsObject(mutableMapOf("constructor" to obj))
                }
                props[key]
            }
            else -> {
                val props = if (obj is JsFunction) obj.props else (obj as NativeFn).props
                if (props.containsKey(key)) props[key] else Unit
            }
        }
        is JsObject -> when {
            obj.props.containsKey(key) -> obj.props[key]
            key == "__proto__" -> obj.proto ?: null
            else -> {
                var p = obj.proto
                var result: Any? = Unit
                val seen = mutableSetOf<JsObject>() // Audit-26 #1
                while (p != null && seen.add(p)) {
                    checkBudget()
                    if (p.props.containsKey(key)) {
                        result = p.props[key]
                        break
                    }
                    p = p.proto
                }
                result
            }
        }
        is JsList -> when (key) {
            "length" -> obj.length.toDouble()
            "join" -> nativeFn("join") { args ->
                val sep = args.getOrNull(0)?.let { toJsString(it) } ?: ","
                cappedArrayJoin(obj, sep)
            }
            "reverse" -> nativeFn("reverse") { _ -> obj.elements.reverse(); obj }
            "push" -> nativeFn("push") { args ->
                // Audit-28 #5: charge retained string payload.
                checkJsNativeSize(
                    obj.elements.size.toLong() + args.size, "push",
                    args.size.toLong() + jsStringPayload(args)
                )
                args.forEach { obj.elements.add(it) }; obj.elements.size.toDouble()
            }
            "pop" -> nativeFn("pop") { _ -> if (obj.elements.isEmpty()) Unit else obj.elements.removeAt(obj.elements.size - 1) }
            "shift" -> nativeFn("shift") { _ -> if (obj.elements.isEmpty()) Unit else obj.elements.removeAt(0) }
            "unshift" -> nativeFn("unshift") { args ->
                checkJsNativeSize(
                    obj.elements.size.toLong() + args.size, "unshift",
                    args.size.toLong() + jsStringPayload(args)
                )
                // Audit-26 #50: add(0) per arg shifted the
                // whole list each time (O(n*k), no tick inside
                // the native call, so the deadline never fired).
                // One bulk insert + charge the budget.
                checkBudget()
                obj.elements.addAll(0, args); obj.elements.size.toDouble()
            }
            "slice" -> nativeFn("slice") { args ->
                val start = args.getOrNull(0)?.let { toNumber(it).toInt() } ?: 0
                val end = args.getOrNull(1)?.let { toNumber(it).toInt() } ?: obj.elements.size
                val s = if (start < 0) maxOf(0, obj.elements.size + start) else minOf(start, obj.elements.size)
                val e = if (end < 0) maxOf(0, obj.elements.size + end) else minOf(end, obj.elements.size)
                JsList(obj.elements.subList(maxOf(0, s), maxOf(s, e)).toMutableList())
            }
            "splice" -> nativeFn("splice") { args ->
                // Audit-18 #7: splice() with NO arguments is
                // a no-op returning [] in JS — the defaults
                // below turned it into "delete everything".
                if (args.isEmpty()) return@nativeFn JsList(mutableListOf())
                val start = args.getOrNull(0)?.let { toNumber(it).toInt() }?.let { if (it < 0) maxOf(0, obj.elements.size + it) else minOf(it, obj.elements.size) } ?: 0
                val deleteCount = args.getOrNull(1)?.let { toNumber(it).toInt() }?.coerceIn(0, obj.elements.size - start) ?: (obj.elements.size - start)
                checkJsNativeSize(
                    obj.elements.size.toLong() - deleteCount + maxOf(0, args.size - 2),
                    "splice",
                    maxOf(0, args.size - 2).toLong() +
                        jsStringPayload(args.drop(2))
                )
                val removed = JsList(obj.elements.subList(start, start + deleteCount).toMutableList())
                // Audit-26 #50: bulk clear/insert instead of
                // per-element removeAt/add shifting (see unshift).
                checkBudget()
                obj.elements.subList(start, start + deleteCount).clear()
                obj.elements.addAll(start, args.drop(2))
                removed
            }
            "indexOf" -> nativeFn("indexOf") { args ->
                // Audit-15 #27: fromIndex is the search START
                // in JS, not a validity check on the first
                // match — [1,2,1].indexOf(1, 1) returned -1
                // here instead of 2, breaking deobfuscation
                // scripts that search with an offset.
                val v = args.getOrNull(0)
                val rawStart = args.getOrNull(1)?.let { toNumber(it).toInt() } ?: 0
                val start = if (rawStart < 0) maxOf(0, obj.elements.size + rawStart) else rawStart
                // Audit-28 (Sedang): drop(start) copied the
                // tail list (uncharged) on every call; scan
                // in place with budget ticks instead.
                var found = -1
                var i = start
                while (i < obj.elements.size) {
                    if (strictEq(obj.elements[i], v)) {
                        found = i
                        break
                    }
                    i++
                    if ((i - start) % 4096 == 0) tickBudget(4096)
                }
                if (found == -1) -1.0 else found.toDouble()
            }
            "map" -> nativeFn("map") { args ->
                val fn = args.getOrNull(0)
                JsList(obj.elements.mapIndexed { i, v -> callAny(fn, listOf(v, i.toDouble(), obj), null) }.toMutableList())
            }
            "filter" -> nativeFn("filter") { args ->
                val fn = args.getOrNull(0)
                JsList(obj.elements.filterIndexed { i, v -> toBoolean(callAny(fn, listOf(v, i.toDouble(), obj), null)) }.toMutableList())
            }
            "forEach" -> nativeFn("forEach") { args ->
                val fn = args.getOrNull(0)
                obj.elements.forEachIndexed { i, v -> callAny(fn, listOf(v, i.toDouble(), obj), null) }
                Unit
            }
            "reduce" -> nativeFn("reduce") { args ->
                val fn = args.getOrNull(0)
                var acc: Any? = if (args.size > 1) args[1] else obj.elements.firstOrNull() ?: Unit
                val startIdx = if (args.size > 1) 0 else 1
                for (i in startIdx until obj.elements.size) acc = callAny(fn, listOf(acc, obj.elements[i], i.toDouble(), obj), null)
                acc
            }
            "concat" -> nativeFn("concat") { args ->
                // Audit-25 #4: `a = a.concat(a)` doubles per
                // iteration; total the result before building it.
                var total = obj.elements.size.toLong()
                var payload = 0L
                for (a in args) {
                    if (a is JsList) {
                        total += a.elements.size
                        payload += jsStringPayload(a.elements)
                    } else {
                        total += 1
                        if (a is String) payload += a.length
                    }
                }
                // Audit-28 #5: charge retained string payload.
                checkJsNativeSize(total, "concat", total + payload)
                val result = JsList(obj.elements.toMutableList())
                args.forEach { a -> when (a) { is JsList -> result.elements.addAll(a.elements); else -> result.elements.add(a) } }
                result
            }
            "find" -> nativeFn("find") { args ->
                val fn = args.getOrNull(0)
                obj.elements.firstOrNull { toBoolean(callAny(fn, listOf(it), null)) } ?: Unit
            }
            "some" -> nativeFn("some") { args ->
                val fn = args.getOrNull(0)
                obj.elements.any { toBoolean(callAny(fn, listOf(it), null)) }
            }
            "every" -> nativeFn("every") { args ->
                val fn = args.getOrNull(0)
                obj.elements.all { toBoolean(callAny(fn, listOf(it), null)) }
            }
            "sort" -> nativeFn("sort") { args ->
                val fn = args.getOrNull(0)
                if (fn == null || fn is Unit) {
                    // Audit-28 (Sedang): the default sort
                    // re-stringified both elements on EVERY
                    // comparison — a list of lists/large
                    // strings paid O(n log n) joins inside
                    // one statement. Compute each key once
                    // (decorate-sort-undecorate, stable via
                    // the index tiebreak) and tick the work.
                    val keys = obj.elements.map { toJsString(it) }
                    tickBudget(obj.elements.size.toLong() / 64 + 1)
                    val order = obj.elements.indices.sortedWith(
                        compareBy<Int> { keys[it] }.thenBy { it }
                    )
                    val sorted = order.map { obj.elements[it] }
                    obj.elements.clear()
                    obj.elements.addAll(sorted)
                } else {
                    var comparisons = 0
                    obj.elements.sortWith { a, b ->
                        if (++comparisons % 1024 == 0) {
                            tickBudget(1024)
                        }
                        toNumber(callAny(fn, listOf(a, b), null)).toInt()
                    }
                }
                obj
            }
            // Audit-17 #6: includes uses SameValueZero in
            // JS (strict equality, except NaN matches NaN) —
            // looseEq made [1].includes("1") true and
            // [NaN].includes(NaN) false.
            "includes" -> nativeFn("includes") { args ->
                val target = args.getOrNull(0)
                // Audit-28 (Sedang): tick the scan (see
                // tickBudget).
                var found = false
                var i = 0
                while (i < obj.elements.size) {
                    val it = obj.elements[i]
                    if (strictEq(it, target) ||
                        (it is Double && target is Double &&
                            it.isNaN() && target.isNaN())
                    ) {
                        found = true
                        break
                    }
                    i++
                    if (i % 4096 == 0) tickBudget(4096)
                }
                found
            }
            "fill" -> nativeFn("fill") { args ->
                val value = args.getOrNull(0)
                val size = obj.elements.size
                val rawStart = args.getOrNull(1)?.takeIf { it !is Unit }
                    ?.let { toNumber(it).toInt() } ?: 0
                val rawEnd = args.getOrNull(2)?.takeIf { it !is Unit }
                    ?.let { toNumber(it).toInt() } ?: size
                val start = if (rawStart < 0) maxOf(0, size + rawStart)
                else minOf(rawStart, size)
                val end = if (rawEnd < 0) maxOf(0, size + rawEnd)
                else minOf(rawEnd, size)
                for (i in start until end) obj.elements[i] = value
                obj
            }
            "toString" -> nativeFn("toString") { _ -> cappedArrayJoin(obj, ",") }
            "flat" -> nativeFn("flat") { _ ->
                var total = 0L
                var payload = 0L
                for (it in obj.elements) {
                    if (it is JsList) {
                        total += it.elements.size
                        payload += jsStringPayload(it.elements)
                    } else {
                        total += 1
                        if (it is String) payload += it.length
                    }
                }
                checkJsNativeSize(total, "flat", total + payload)
                val result = JsList()
                obj.elements.forEach { if (it is JsList) result.elements.addAll(it.elements) else result.elements.add(it) }
                result
            }
            else -> if (obj.props.containsKey(key)) obj.props[key]
                else key.toIntOrNull()?.takeIf { it.toString() == key }?.let { obj[it] } ?: Unit
        }
        is String -> when (key) {
            "length" -> obj.length.toDouble()
            "split" -> nativeFn("split") { args ->
                val sep = args.getOrNull(0)
                // Audit-19 #9: the limit argument caps the
                // result count (0 -> [], negative -> no cap).
                val limit = args.getOrNull(1)?.let { toNumber(it).toInt() }
                if (sep is String && sep.isEmpty()) {
                    checkJsNativeSize(obj.length.toLong(), "split")
                }
                // Audit-26 #83: count parts before building
                // them (the list was allocated, then checked).
                val sepStr = when {
                    sep == null || sep is Unit -> null
                    sep is String -> sep
                    else -> toJsString(sep)
                }
                if (sepStr != null && sepStr.isNotEmpty() &&
                    (limit == null || limit < 0 || limit > JS_MAX_NATIVE_SIZE)
                ) {
                    var count = 1L
                    var at = obj.indexOf(sepStr)
                    while (at >= 0) {
                        count++
                        if (count > JS_MAX_NATIVE_SIZE) {
                            throw JsExecutionLimitExceeded(
                                "split result exceeds max native size of $JS_MAX_NATIVE_SIZE"
                            )
                        }
                        at = obj.indexOf(sepStr, at + sepStr.length)
                    }
                }
                val parts = when {
                    sepStr == null -> listOf<Any?>(obj)
                    sepStr.isEmpty() -> obj.map { it.toString() as Any? }
                    limit != null && limit > 0 ->
                        obj.split(sepStr, limit = limit).map { it as Any? }
                    else -> obj.split(sepStr).map { it as Any? }
                }
                checkJsNativeSize(
                    parts.size.toLong(), "split", obj.length.toLong()
                )
                JsList((if (limit == null || limit < 0) parts else parts.take(limit)).toMutableList())
            }
            "join" -> nativeFn("join") { args -> obj } // strings don't have join but just in case
            "concat" -> nativeFn("concat") { args ->
                cappedJoin(listOf(obj) + args.map { toJsString(it) }, "")
            }
            // Audit-19 #7: replace() substitutes only the
            // FIRST occurrence whatever the pattern type
            // (the non-String branch replaced all), and the
            // replacement expands $$, $&, $` and $' as in JS.
            "replace" -> nativeFn("replace") { args ->
                jsReplaceFirst(obj, toJsString(args.getOrNull(0)), toJsString(args.getOrNull(1)))
            }
            "replaceAll" -> nativeFn("replaceAll") { args ->
                jsReplaceAll(obj, toJsString(args.getOrNull(0)), toJsString(args.getOrNull(1)))
            }
            "indexOf" -> nativeFn("indexOf") { args ->
                // Audit-15 #27 (string sibling): the position
                // argument was ignored here too.
                // Audit-20 #11: explicit undefined = default.
                val rawStart = args.getOrNull(1)?.takeIf { it !is Unit }?.let { toNumber(it).toInt() } ?: 0
                val start = if (rawStart < 0) 0 else minOf(rawStart, obj.length)
                val needle = toJsString(args.getOrNull(0))
                tickStringScan(obj.length - start, needle.length)
                obj.indexOf(needle, start).toDouble()
            }
            // Audit-19 #8: the position argument counts for
            // these four too (indexOf learned it in
            // Audit-15 #27). endsWith's second argument is
            // the END position, as in JS.
            "lastIndexOf" -> nativeFn("lastIndexOf") { args ->
                val rawPos = args.getOrNull(1)?.takeIf { it !is Unit }?.let { toNumber(it).toInt() } ?: obj.length
                val needle = toJsString(args.getOrNull(0))
                tickStringScan(obj.length, needle.length)
                obj.lastIndexOf(needle, rawPos.coerceIn(0, obj.length)).toDouble()
            }
            "includes" -> nativeFn("includes") { args ->
                val rawPos = args.getOrNull(1)?.takeIf { it !is Unit }?.let { toNumber(it).toInt() } ?: 0
                val needle = toJsString(args.getOrNull(0))
                tickStringScan(obj.length, needle.length)
                obj.indexOf(needle, rawPos.coerceIn(0, obj.length)) >= 0
            }
            "startsWith" -> nativeFn("startsWith") { args ->
                val rawPos = args.getOrNull(1)?.takeIf { it !is Unit }?.let { toNumber(it).toInt() } ?: 0
                val needle = toJsString(args.getOrNull(0))
                tickStringScan(needle.length, needle.length)
                obj.startsWith(needle, rawPos.coerceIn(0, obj.length))
            }
            "endsWith" -> nativeFn("endsWith") { args ->
                val rawEnd = args.getOrNull(1)?.takeIf { it !is Unit }?.let { toNumber(it).toInt() } ?: obj.length
                val needle = toJsString(args.getOrNull(0))
                tickStringScan(needle.length, needle.length)
                obj.substring(0, rawEnd.coerceIn(0, obj.length)).endsWith(needle)
            }
            "slice" -> nativeFn("slice") { args ->
                val start = args.getOrNull(0)?.let { toNumber(it).toInt() }?.let { if (it < 0) maxOf(0, obj.length + it) else minOf(it, obj.length) } ?: 0
                val end = args.getOrNull(1)?.let { toNumber(it).toInt() }?.let { if (it < 0) maxOf(0, obj.length + it) else minOf(it, obj.length) } ?: obj.length
                if (end <= start) "" else {
                    chargeJsAllocation((end - start).toLong())
                    obj.substring(start, end)
                }
            }
            "substr" -> nativeFn("substr") { args ->
                val start = args.getOrNull(0)?.let { toNumber(it).toInt() }?.let { if (it < 0) maxOf(0, obj.length + it) else minOf(it, obj.length) } ?: 0
                val len = args.getOrNull(1)?.let { toNumber(it).toInt() } ?: (obj.length - start)
                if (len <= 0) "" else {
                    val e = minOf(start + len, obj.length)
                    chargeJsAllocation((e - start).toLong())
                    obj.substring(start, e)
                }
            }
            "substring" -> nativeFn("substring") { args ->
                val a = args.getOrNull(0)?.let { toNumber(it).toInt().coerceIn(0, obj.length) } ?: 0
                val b = args.getOrNull(1)?.let { toNumber(it).toInt().coerceIn(0, obj.length) } ?: obj.length
                chargeJsAllocation(abs(a - b).toLong())
                obj.substring(minOf(a, b), maxOf(a, b))
            }
            "charAt" -> nativeFn("charAt") { args ->
                val i = args.getOrNull(0)?.let { toNumber(it).toInt() } ?: 0
                if (i < 0 || i >= obj.length) "" else obj[i].toString()
            }
            "charCodeAt" -> nativeFn("charCodeAt") { args ->
                val i = args.getOrNull(0)?.let { toNumber(it).toInt() } ?: 0
                if (i < 0 || i >= obj.length) Double.NaN else obj[i].code.toDouble()
            }
            "codePointAt" -> nativeFn("codePointAt") { args ->
                val i = args.getOrNull(0)?.let { toNumber(it).toInt() } ?: 0
                if (i < 0 || i >= obj.length) Double.NaN else obj[i].code.toDouble()
            }
            // Audit-26 #83: check BEFORE allocating, and a
            // same-size transform of a legit large string is
            // fine (the old code allocated, then rejected).
            "toUpperCase", "toLocaleUpperCase" -> nativeFn("toUpperCase") { _ ->
                checkJsNativeSize(
                    obj.length.toLong() / 4, "toUpperCase", obj.length.toLong()
                )
                obj.uppercase()
            }
            "toLowerCase", "toLocaleLowerCase" -> nativeFn("toLowerCase") { _ ->
                checkJsNativeSize(
                    obj.length.toLong() / 4, "toLowerCase", obj.length.toLong()
                )
                obj.lowercase()
            }
            "trim" -> nativeFn("trim") { _ -> obj.trim() }
            "trimStart", "trimLeft" -> nativeFn("trimStart") { _ -> obj.trimStart() }
            "trimEnd", "trimRight" -> nativeFn("trimEnd") { _ -> obj.trimEnd() }
            "repeat" -> nativeFn("repeat") { args ->
                // Audit-14 #6: the Audit-13 #12 cap bounded the
                // count, but the RESULT is obj.length x count —
                // "x".repeat(100000).repeat(1000000) chained to a
                // ~1e11-char allocation. Cap the result size.
                val count = toNumber(args.getOrNull(0)).toInt().coerceIn(0, JS_MAX_NATIVE_SIZE)
                if (obj.isNotEmpty() && count > JS_MAX_NATIVE_SIZE / obj.length) {
                    throw JsExecutionLimitExceeded("repeat result exceeds max native size of $JS_MAX_NATIVE_SIZE")
                }
                chargeJsAllocation(obj.length.toLong() * count)
                obj.repeat(count)
            }
            "padStart" -> nativeFn("padStart") { args ->
                val len = toNumber(args.getOrNull(0)).toInt().coerceIn(0, JS_MAX_NATIVE_SIZE); val pad = args.getOrNull(1)?.let { toJsString(it) } ?: " "
                // Audit-14 #6: pad.repeat(len) allocated
                // pad.length x len before the takeLast — repeat
                // the pad only as often as the gap needs.
                if (obj.length >= len || pad.isEmpty()) obj else {
                    // Audit-25 #4: truncate the pad first — a
                    // huge pad string must not be repeated whole
                    // just to keep its last few characters.
                    val needed = len - obj.length
                    val padPart = if (pad.length >= needed) pad.takeLast(needed)
                    else pad.repeat((needed + pad.length - 1) / pad.length).takeLast(needed)
                    chargeJsAllocation(len.toLong())
                    padPart + obj
                }
            }
            "padEnd" -> nativeFn("padEnd") { args ->
                val len = toNumber(args.getOrNull(0)).toInt().coerceIn(0, JS_MAX_NATIVE_SIZE); val pad = args.getOrNull(1)?.let { toJsString(it) } ?: " "
                // Audit-14 #6: see padStart.
                if (obj.length >= len || pad.isEmpty()) obj else {
                    val needed = len - obj.length
                    val padPart = if (pad.length >= needed) pad.take(needed)
                    else pad.repeat((needed + pad.length - 1) / pad.length).take(needed)
                    chargeJsAllocation(len.toLong())
                    obj + padPart
                }
            }
            "toString" -> nativeFn("toString") { _ -> obj }
            "valueOf" -> nativeFn("valueOf") { _ -> obj }
            "match" -> nativeFn("match") { args ->
                val pattern = toJsString(args.getOrNull(0))
                try {
                    // Audit-15 #6: a script-controlled regex
                    // ran with no time bound — the budget is
                    // only checked between statements, so a
                    // catastrophic-backtracking pattern hung
                    // the calling thread forever. The matcher
                    // reads its input through this CharSequence,
                    // which aborts once the eval deadline
                    // passes; the exception lands in the catch
                    // below and the call returns null.
                    val result = Regex(pattern).find(
                        DeadlineCharSequence(obj, startMark + maxExecutionTime)
                    )
                    if (result == null) null
                    else JsList(result.groupValues.map { it as Any? }.toMutableList())
                } catch (_: Exception) { null }
            }
            else -> key.toIntOrNull()?.let {
                if (it >= 0 && it < obj.length) obj[it].toString() else Unit
            } ?: Unit
        }
        is Double -> when (key) {
            "toString" -> nativeFn("toString") { args ->
                val radix = args.getOrNull(0)?.let { toNumber(it).toInt() } ?: 10
                if (radix == 10) toJsString(obj) else obj.toLong().toString(radix)
            }
            "toFixed" -> nativeFn("toFixed") { args ->
                val digits = (args.getOrNull(0)?.let { toNumber(it).toInt() } ?: 0).coerceIn(0, 20)
                val factor = 10.0.pow(digits)
                val rounded = round(obj * factor) / factor
                val sign = if (rounded < 0) "-" else ""
                val absVal = abs(rounded)
                val intPart = absVal.toLong()
                val fracPart = round((absVal - intPart) * factor).toLong()
                val fracStr = fracPart.toString().padStart(digits, '0')
                if (digits == 0) "$sign$intPart" else "$sign$intPart.$fracStr"
            }
            else -> Unit
        }
        else -> Unit
    }

    // Audit-23 #19: expand spread arguments.
    private fun evalArgs(argNodes: List<Node>, scope: Scope): List<Any?> {
        val args = mutableListOf<Any?>()
        for (arg in argNodes) {
            if (arg is SpreadExpr) {
                when (val v = evalExpr(arg.expr, scope)) {
                    is JsList -> {
                        checkJsNativeSize(
                            args.size.toLong() + v.elements.size, "spread args",
                            v.elements.size.toLong()
                        )
                        args.addAll(v.elements)
                    }
                    is String -> {
                        checkJsNativeSize(
                            args.size.toLong() + v.length, "spread args",
                            v.length.toLong()
                        )
                        v.forEach { args.add(it.toString()) }
                    }
                    else -> {}
                }
            } else {
                args.add(evalExpr(arg, scope))
            }
        }
        return args
    }

    private fun evalCall(node: CallExpr, scope: Scope): Any? {
        val (callee, thisVal) = resolveCallee(node.callee, scope)
        // Audit-25 #30: direct eval — the callee is the global
        // eval reached through its own name, so the code runs
        // in the caller's scope (reads/writes locals, `var`
        // lands in the caller's function scope). An alias or
        // member call is indirect and stays global. A
        // non-string argument is returned as-is, per JS.
        if (node.callee is Ident && node.callee.name == "eval" &&
            callee === evalNativeFn
        ) {
            val args = evalArgs(node.args, scope)
            val code = args.getOrNull(0)
            if (code !is String) return code
            // Audit-27 #1: direct eval bypasses callAny, so
            // count it against the same call-depth budget
            // (eval(eval(eval(...))) must not overflow).
            if (++callDepth > JS_MAX_CALL_DEPTH) {
                callDepth--
                throw JsExecutionLimitExceeded(
                    "JS call nesting exceeds $JS_MAX_CALL_DEPTH"
                )
            }
            try {
                return evalInternal(code, scope)
            } finally {
                callDepth--
            }
        }
        // Audit-22 #3: optional chain short-circuits the
        // WHOLE chain — arguments must not evaluate when the
        // callee came from a nullish optional link.
        if (node.optional && (callee == null || callee is Unit)) return Unit
        val args = evalArgs(node.args, scope)
        return callAny(callee, args, thisVal)
    }

    private fun resolveCallee(calleeNode: Node, scope: Scope): Pair<Any?, Any?> {
        return if (calleeNode is MemberExpr) {
            val obj = evalExpr(calleeNode.obj, scope)
            if (calleeNode.optional && (obj == null || obj is Unit)) {
                return Unit to obj
            }
            val key = propKey(calleeNode.prop, calleeNode.computed, scope)
            getMember(obj, key) to obj
        } else {
            evalExpr(calleeNode, scope) to null
        }
    }

    private fun evalNew(node: NewExpr, scope: Scope): Any? {
        val callee = evalExpr(node.callee, scope)
        val args = evalArgs(node.args, scope)
        // NativeFn constructors (e.g. Array) return their value directly
        if (callee is NativeFn) return callee.fn(args)
        val proto = (callee as? JsFunction)
            ?.let { getMember(it, "prototype") as? JsObject }
        val thisVal = JsObject(constructor = callee as? JsFunction, proto = proto)
        val result = callAny(callee, args, thisVal)
        // JS 'new' returns the constructed object unless the
        // constructor explicitly returns an object (array and
        // function returns count as objects too).
        return if (result is JsObject || result is JsList ||
            result is JsFunction || result is NativeFn
        ) result else thisVal
    }

    private fun callAny(callee: Any?, args: List<Any?>, thisVal: Any?): Any? {
        // Audit-27 #1: recursive JS functions (and native
        // callbacks like map/filter re-entering JS) were
        // unbounded; the instruction budget only trips
        // after the stack is already gone.
        if (++callDepth > JS_MAX_CALL_DEPTH) {
            callDepth--
            throw JsExecutionLimitExceeded(
                "JS call nesting exceeds $JS_MAX_CALL_DEPTH"
            )
        }
        try {
            return callAnyInner(callee, args, thisVal)
        } finally {
            callDepth--
        }
    }

    private fun callAnyInner(callee: Any?, args: List<Any?>, thisVal: Any?): Any? = when (callee) {
        is NativeFn -> callee.fn(args)
        is JsFunction -> {
            // Audit-21 #6: the function's own name lives in a
            // scope between the closure and the call scope —
            // visible to the body (recursion) but not outside,
            // and still shadowed by a same-named parameter.
            val nameScope = Scope(callee.closure)
            if (callee.name != null && callee.bindName) nameScope.define(callee.name, callee)
            val fnScope = Scope(nameScope, isFunctionRoot = true)
            // Audit-24 #36: arrows capture this/arguments.
            fnScope.define(
                "this",
                if (callee.arrow) callee.closure.get("this") else thisVal
            )
            fnScope.define(
                "arguments",
                if (callee.arrow) callee.closure.get("arguments")
                else JsList(args.toMutableList())
            )
            callee.params.forEachIndexed { i, p -> fnScope.define(p, args.getOrElse(i) { Unit }) }
            callee.restParam?.let { rest ->
                fnScope.define(rest, JsList(args.drop(callee.params.size).toMutableList()))
            }
            try {
                for (s in callee.body) execNode(s, fnScope)
                // Audit-25 #29: falling off the end of a
                // function returns undefined in JS — not the
                // last statement's value (that is eval/script
                // completion, a different thing).
                Unit
            } catch (r: ReturnSignal) {
                r.value
            }
        }
        else -> Unit
    }
}

// Audit-23 #20: bounded JSON parser producing interpreter
// values (JsObject/JsList/Double/String/Boolean/null).
// Invalid input yields Unit (undefined) instead of throwing
// out of the eval, matching this interpreter's lenient
// failure style.
private fun parseJsonValue(src: String): Any? {
    var pos = 0
    fun fail(): Nothing = throw IllegalArgumentException("bad json")
    fun ws() {
        // Audit-24 #36: JSON whitespace is exactly these four.
        while (pos < src.length &&
            (src[pos] == ' ' || src[pos] == '\t' || src[pos] == '\n' || src[pos] == '\r')
        ) pos++
    }
    fun parseString(): String {
        if (pos >= src.length || src[pos] != '"') fail()
        pos++
        val sb = StringBuilder()
        while (pos < src.length) {
            val c = src[pos++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (pos >= src.length) fail()
                    when (val e = src[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > src.length) fail()
                            val hex = src.substring(pos, pos + 4)
                            pos += 4
                            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) fail()
                            sb.append(hex.toInt(16).toChar())
                        }
                        else -> fail()
                    }
                }
                else -> { if (c < ' ') fail(); sb.append(c) }
            }
        }
        fail()
    }
    fun parseValue(depth: Int): Any? {
        if (depth > 100) fail()
        ws()
        if (pos >= src.length) fail()
        return when (src[pos]) {
            '{' -> {
                pos++
                val props = mutableMapOf<String, Any?>()
                ws()
                if (pos < src.length && src[pos] == '}') {
                    pos++
                    return JsObject(props)
                }
                while (true) {
                    ws()
                    val key = parseString()
                    ws()
                    if (pos >= src.length || src[pos] != ':') fail()
                    pos++
                    if (!props.containsKey(key)) {
                        checkJsNativeSize(props.size.toLong() + 1, "JSON object", 1)
                    }
                    props[key] = parseValue(depth + 1)
                    ws()
                    if (pos >= src.length) fail()
                    when (src[pos]) {
                        ',' -> pos++
                        '}' -> {
                            pos++
                            return JsObject(props)
                        }
                        else -> fail()
                    }
                }
                @Suppress("UNREACHABLE_CODE") JsObject(props)
            }
            '[' -> {
                pos++
                val elems = mutableListOf<Any?>()
                ws()
                if (pos < src.length && src[pos] == ']') {
                    pos++
                    return JsList(elems)
                }
                while (true) {
                    checkJsNativeSize(elems.size.toLong() + 1, "JSON array", 1)
                    elems.add(parseValue(depth + 1))
                    ws()
                    if (pos >= src.length) fail()
                    when (src[pos]) {
                        ',' -> pos++
                        ']' -> {
                            pos++
                            return JsList(elems)
                        }
                        else -> fail()
                    }
                }
                @Suppress("UNREACHABLE_CODE") JsList(elems)
            }
            '"' -> parseString()
            't' -> {
                if (!src.startsWith("true", pos)) fail()
                pos += 4
                true
            }
            'f' -> {
                if (!src.startsWith("false", pos)) fail()
                pos += 5
                false
            }
            'n' -> {
                if (!src.startsWith("null", pos)) fail()
                pos += 4
                null
            }
            else -> {
                // Audit-24 #36: strict JSON number grammar —
                // +1/.5/01/1. used to parse via toDoubleOrNull.
                val start = pos
                if (pos < src.length && src[pos] == '-') pos++
                if (pos >= src.length) fail()
                if (src[pos] == '0') pos++
                else if (src[pos] in '1'..'9') {
                    while (pos < src.length && src[pos].isDigit()) pos++
                } else fail()
                if (pos < src.length && src[pos] == '.') {
                    pos++
                    if (pos >= src.length || !src[pos].isDigit()) fail()
                    while (pos < src.length && src[pos].isDigit()) pos++
                }
                if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                    pos++
                    if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                    if (pos >= src.length || !src[pos].isDigit()) fail()
                    while (pos < src.length && src[pos].isDigit()) pos++
                }
                src.substring(start, pos).toDoubleOrNull() ?: fail()
            }
        }
    }
    return try {
        val value = parseValue(0)
        ws()
        if (pos != src.length) fail()
        value
    } catch (e: Exception) {
        Unit
    }
}

// Audit-23 #20: JSON.stringify — undefined/functions are
// omitted from objects and become null in arrays; non-finite
// numbers become null; cycles degrade to null.
private fun stringifyJsonValue(value: Any?): String? {
    fun esc(s: String): String {
        val sb = StringBuilder()
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') {
                    sb.append("\\u")
                    sb.append(c.code.toString(16).padStart(4, '0'))
                } else sb.append(c)
            }
        }
        sb.append('"')
        checkJsNativeSize(sb.length.toLong(), "JSON stringify")
        return sb.toString()
    }
    fun write(v: Any?, seen: MutableSet<Any>, depth: Int = 0): String? = when {
        // Audit-27 #1: loop-nested (non-cyclic) values.
        depth > JS_MAX_STRINGIFY_DEPTH -> "null"
        else -> when (v) {
        null -> "null"
        is Unit, is JsFunction, is NativeFn -> null
        is Boolean -> v.toString()
        is Double -> if (v.isFinite()) toJsString(v) else "null"
        is String -> esc(v)
        // Audit-25 #4: shared (non-cyclic) references expand
        // multiplicatively when nested, so stringify output is
        // capped at every level, not just the top.
        is JsList -> {
            if (!seen.add(v)) "null" else {
                val body = cappedJoin(
                    v.elements.map { write(it, seen, depth + 1) ?: "null" }, ","
                )
                seen.remove(v)
                checkJsNativeSize(body.length.toLong() + 2, "JSON stringify")
                "[$body]"
            }
        }
        is JsObject -> {
            if (!seen.add(v)) "null" else {
                val parts = v.props.entries.mapNotNull { (k, prop) ->
                    write(prop, seen, depth + 1)?.let { cappedConcat(cappedConcat(esc(k), ":"), it) }
                }
                seen.remove(v)
                val body = cappedJoin(parts, ",")
                checkJsNativeSize(body.length.toLong() + 2, "JSON stringify")
                "{$body}"
            }
        }
        else -> esc(toJsString(v))
        }
    }
    return write(value, mutableSetOf())
}

// Wrapper so we can store Kotlin lambdas as "callable" values
private class NativeFn(val fn: (List<Any?>) -> Any?, val name: String, val props: MutableMap<String, Any?> = mutableMapOf()) {
    override fun toString(): String = "function $name() { [native code] }"
}
