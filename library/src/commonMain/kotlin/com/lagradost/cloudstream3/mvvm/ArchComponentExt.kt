package com.lagradost.cloudstream3.mvvm

import androidx.annotation.AnyThread
import com.lagradost.api.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.utils.AppDebug
import com.lagradost.cloudstream3.utils.Coroutines.ioWork
import com.lagradost.cloudstream3.utils.WorkerThread
import kotlinx.coroutines.*
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

const val DEBUG_EXCEPTION = "THIS IS A DEBUG EXCEPTION!"
const val DEBUG_PRINT = "DEBUG PRINT"

class DebugException(message: String) : Exception("$DEBUG_EXCEPTION\n$message")

inline fun debugException(message: () -> String) {
    if (AppDebug.isDebug) {
        throw DebugException(message.invoke())
    }
}

inline fun debugPrint(tag: String = DEBUG_PRINT, message: () -> String) {
    if (AppDebug.isDebug) {
        Log.d(tag, message.invoke())
    }
}

inline fun debugWarning(message: () -> String) {
    if (AppDebug.isDebug) {
        logError(DebugException(message.invoke()))
    }
}

inline fun debugAssert(assert: () -> Boolean, message: () -> String) {
    if (AppDebug.isDebug && assert.invoke()) {
        throw DebugException(message.invoke())
    }
}

inline fun debugWarning(assert: () -> Boolean, message: () -> String) {
    if (AppDebug.isDebug && assert.invoke()) {
        logError(DebugException(message.invoke()))
    }
}

sealed class Resource<out T> {
    data class Success<out T>(val value: T) : Resource<T>()
    data class Failure(
        val isNetworkError: Boolean,
        val errorString: String,
    ) : Resource<Nothing>()

    data class Loading(val url: String? = null) : Resource<Nothing>()

    companion object {
        fun <T> fromResult(result: Result<T>) : Resource<T> {
            // Audit-29 C#5: a successful null (nullable T) is
            // still a success — keying off getOrNull() turned
            // it into a fabricated Failure.
            val error = result.exceptionOrNull()
            return if (error == null) {
                @Suppress("UNCHECKED_CAST")
                Success(result.getOrNull() as T)
            } else {
                throwAbleToResource(error)
            }
        }
    }
}

fun logError(throwable: Throwable) {
    Log.d("ApiError", "-------------------------------------------------------------------")
    Log.d("ApiError", "safeApiCall: " + throwable.message)
    throwable.printStackTrace()
    Log.d("ApiError", "-------------------------------------------------------------------")
}

@Deprecated(
    "Outdated function, use `safe` instead",
    replaceWith = ReplaceWith("safe"),
    level = DeprecationLevel.ERROR
)
fun <T> normalSafeApiCall(apiCall: () -> T): T? {
    return try {
        apiCall.invoke()
    } catch (throwable: Throwable) {
        logError(throwable)
        return null
    }
}

/** Catches any exception (or error) and only logs it.
 * Will return null on exceptions. */
fun <T> safe(apiCall: () -> T): T? {
    return try {
        apiCall.invoke()
    } catch (throwable: CancellationException) {
        // Fork fix (audit #7): cancellation is not an error; never swallow it.
        throw throwable
    } catch (throwable: Throwable) {
        logError(throwable)
        return null
    }
}

/** Catches any exception (or error) and only logs it.
 * Will return null on exceptions. */
suspend fun <T> safeAsync(apiCall: suspend () -> T): T? {
    return try {
        apiCall.invoke()
    } catch (throwable: CancellationException) {
        // Fork fix (audit #7): cancellation is not an error; never swallow it.
        throw throwable
    } catch (throwable: Throwable) {
        logError(throwable)
        return null
    }
}

@Deprecated(
    "Outdated function, use `safeAsync` instead",
    replaceWith = ReplaceWith("safeAsync"),
    level = DeprecationLevel.ERROR
)
suspend fun <T> suspendSafeApiCall(apiCall: suspend () -> T): T? {
    return try {
        apiCall.invoke()
    } catch (throwable: Throwable) {
        logError(throwable)
        return null
    }
}

fun Throwable.getAllMessages(): String {
    // Audit-29 C#5 (bundel Rendah): iterative with a depth
    // cap and cycle guard — a hand-built cause cycle used
    // to recurse until StackOverflow in error reporting.
    val out = StringBuilder()
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 32 && seen.add(current)) {
        if (depth > 0) out.append('\n')
        out.append(current.message ?: "")
        current = current.cause
        depth++
    }
    return out.toString()
}

// Audit-14 #41: compiled once — this regex used to be
// rebuilt for every stack-trace line of every error.
private val STACK_TRACE_FILE_REGEX = Regex("""\(([^)]+)\)$""")

fun Throwable.getStackTracePretty(showMessage: Boolean = true): String {
    val prefix = if (showMessage) this.message?.let { "$it\n" } ?: "" else ""
    return prefix + this.stackTraceToString()
        .lines()
        .mapNotNull { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("at ")) return@mapNotNull null
            // pull "File.kt:42" out of "at com.pkg.Class.method(File.kt:42)"
            STACK_TRACE_FILE_REGEX.find(trimmed)?.groupValues?.get(1)
                ?.replace(":", " ")
        }
        .joinToString("\n")
}

fun <T> safeFail(throwable: Throwable): Resource<T> {
    val stackTraceMsg = throwable.getStackTracePretty()
    return Resource.Failure(false, stackTraceMsg)
}

fun CoroutineScope.launchSafe(
    context: CoroutineContext = EmptyCoroutineContext,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    block: suspend CoroutineScope.() -> Unit
): Job {
    val obj: suspend CoroutineScope.() -> Unit = {
        try {
            block()
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: Throwable) {
            logError(throwable)
        }
    }

    return this.launch(context, start, obj)
}

expect fun <T> platformThrowAbleToResource(throwable: Throwable): Resource<T>

fun <T> throwAbleToResource(
    throwable: Throwable
): Resource<T> = throwAbleToResource(throwable, 0)

private fun <T> throwAbleToResource(
    throwable: Throwable,
    depth: Int
): Resource<T> {
    return when (throwable) {
        is NullPointerException -> {
            val traceLine = throwable.stackTraceToString()
                .lines()
                .firstOrNull { it.contains("provider.kt", ignoreCase = true) }
                ?.let { STACK_TRACE_FILE_REGEX.find(it)?.groupValues?.get(1) }
            if (traceLine != null) {
                return Resource.Failure(
                    false,
                    "NullPointerException at $traceLine\nSite might have updated or added Cloudflare/DDOS protection"
                )
            }
            safeFail(throwable)
        }

        is ErrorLoadingException -> {
            Resource.Failure(
                true,
                throwable.message ?: "Error loading, try again later."
            )
        }

        is NotImplementedError -> {
            Resource.Failure(false, "This operation is not implemented.")
        }

        is CancellationException -> {
            // Audit-29 C#5: bound the cause walk like
            // getAllMessages — a cause cycle recursed forever.
            if (depth >= 32) {
                safeFail(throwable)
            } else {
                throwable.cause?.let {
                    throwAbleToResource(it, depth + 1)
                } ?: safeFail(throwable)
            }
        }

        else -> platformThrowAbleToResource(throwable)
    }
}

@AnyThread
suspend fun <T> safeApiCall(
    @WorkerThread apiCall: suspend () -> T,
): Resource<T> {
    return apiCall.ioWork { work ->
        try {
            Resource.Success(work.invoke())
        } catch (throwable: TimeoutCancellationException) {
            // A withTimeout inside the call expiring is a failed call,
            // not a cancellation of the caller (audit sesi 15 #3).
            logError(throwable)
            throwAbleToResource(throwable)
        } catch (throwable: CancellationException) {
            throw throwable
        } catch (throwable: Throwable) {
            logError(throwable)
            throwAbleToResource(throwable)
        }
    }
}
