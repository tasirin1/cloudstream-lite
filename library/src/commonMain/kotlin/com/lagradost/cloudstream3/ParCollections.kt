package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.coroutines.cancellation.CancellationException

// Audit-23 #47: amap fanned out without any bound — a page
// with thousands of buttons/scripts/URLs became thousands of
// concurrent requests. Concurrency is capped per amap call
// (nested calls get their own semaphore, so no deadlock).
private const val AMAP_MAX_CONCURRENT = 16

// Audit-24 #27: nested amap multiplied permits (16x16=256
// concurrent fetches). Depth travels in the coroutine
// context and each nesting level halves its permits, so
// total concurrency stays bounded without a global
// semaphore that nested calls could deadlock on.
private class AmapDepth(val depth: Int) :
    kotlin.coroutines.AbstractCoroutineContextElement(AmapDepth) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<AmapDepth>
}

private suspend fun amapSemaphore(): Pair<Semaphore, AmapDepth> {
    val depth = currentCoroutineContext()[AmapDepth]?.depth ?: 0
    val permits = (AMAP_MAX_CONCURRENT shr depth).coerceAtLeast(1)
    return Semaphore(permits) to AmapDepth(depth + 1)
}

// Audit-27 (Sedang): halving permits per level still
// multiplies out (16 x 8 x 4 x 2 x 1 x 1 ... — every
// parent at depth >= 4 could fan out one more child, so
// total concurrency was not actually bounded). From
// depth 2 down, items run sequentially in the calling
// coroutine: worst case is 16 x 8 leaf tasks, and deep
// nesting (provider -> episodes -> sources) keeps its
// outer parallelism where it matters.
private suspend fun amapDepth(): Int =
    currentCoroutineContext()[AmapDepth]?.depth ?: 0

private const val AMAP_MAX_PARALLEL_DEPTH = 2

/**
 * Short for "Asynchronous Map", runs on all values concurrently,
 * this means that if you are not doing networking, you should use a regular map
 */
@Throws(CancellationException::class)
suspend fun <K, V, R> Map<out K, V>.amap(f: suspend (Map.Entry<K, V>) -> R): List<R> =
    coroutineScope {
        ensureActive()
        if (amapDepth() >= AMAP_MAX_PARALLEL_DEPTH) {
            return@coroutineScope entries.map { f(it) }
        }
        val (semaphore, depth) = amapSemaphore()
        entries.chunked(64).flatMap { chunk ->
            chunk.map { async(depth) { semaphore.withPermit { f(it) } } }
                .map { it.await() }
        }
    }

/**
 * Short for "Asynchronous Parallel Map", but is not really parallel, only concurrent.
 */
@Deprecated(
    "This blocks with runBlocking, and should not be used inside a suspended context",
    replaceWith = ReplaceWith("amap(f)", "com.lagradost.cloudstream3.amap"),
    level = DeprecationLevel.ERROR
)
@Throws(CancellationException::class)
fun <K, V, R> Map<out K, V>.apmap(f: suspend (Map.Entry<K, V>) -> R): List<R> = runBlocking {
    map { async { f(it) } }.map { it.await() }
}

/**
 * Short for "Asynchronous Map", runs on all values concurrently,
 * this means that if you are not doing networking, you should use a regular map
 */
@Throws(CancellationException::class)
suspend fun <A, B> List<A>.amap(f: suspend (A) -> B): List<B> =
    amapLimited(AMAP_MAX_CONCURRENT, f)

/**
 * Perf #1/#3: amap with an explicit, smaller concurrency cap
 * for heavy work (dex loading, provider search) where the
 * default 16-way fan-out spikes CPU/RAM on weak devices.
 * Nesting still halves permits via AmapDepth.
 */
suspend fun <A, B> List<A>.amapLimited(permits: Int, f: suspend (A) -> B): List<B> =
    coroutineScope {
        ensureActive()
        val depth = currentCoroutineContext()[AmapDepth]?.depth ?: 0
        if (depth >= AMAP_MAX_PARALLEL_DEPTH) {
            return@coroutineScope map { f(it) }
        }
        val capped = (permits.coerceAtLeast(1) shr depth).coerceAtLeast(1)
        val semaphore = Semaphore(capped)
        val childDepth = AmapDepth(depth + 1)
        chunked(64).flatMap { chunk ->
            chunk.map { async(childDepth) { semaphore.withPermit { f(it) } } }
                .map { it.await() }
        }
    }

/**
 * Short for "Asynchronous Parallel Map", but is not really parallel, only concurrent.
 */
@Deprecated(
    "This blocks with runBlocking, and should not be used inside a suspended context",
    replaceWith = ReplaceWith("amap(f)", "com.lagradost.cloudstream3.amap"),
    level = DeprecationLevel.ERROR
)
@Throws(CancellationException::class)
fun <A, B> List<A>.apmap(f: suspend (A) -> B): List<B> = runBlocking {
    map { async { f(it) } }.map { it.await() }
}

/**
 * Short for "Asynchronous Parallel Map" with an Index, but is not really parallel, only concurrent.
 */
@Deprecated(
    "This blocks with runBlocking, and should not be used inside a suspended context",
    replaceWith = ReplaceWith("amapIndexed(f)", "com.lagradost.cloudstream3.amapIndexed"),
    level = DeprecationLevel.ERROR
)
@Throws(CancellationException::class)
fun <A, B> List<A>.apmapIndexed(f: suspend (index: Int, A) -> B): List<B> = runBlocking {
    mapIndexed { index, a -> async { f(index, a) } }.map { it.await() }
}

/**
 * Short for "Asynchronous Map" with an Index, runs on all values concurrently,
 * this means that if you are not doing networking, you should use a regular mapIndexed
 */
@Throws(CancellationException::class)
suspend fun <A, B> List<A>.amapIndexed(f: suspend (index: Int, A) -> B): List<B> =
    coroutineScope {
        ensureActive()
        if (amapDepth() >= AMAP_MAX_PARALLEL_DEPTH) {
            return@coroutineScope withIndex().map { (index, a) -> f(index, a) }
        }
        val (semaphore, depth) = amapSemaphore()
        withIndex().chunked(64).flatMap { chunk ->
            chunk.map { (index, a) ->
                async(depth) { semaphore.withPermit { f(index, a) } }
            }.map { it.await() }
        }
    }

/**
 * Short for "Argument Asynchronous Map" because it allows for a variadic number of paramaters.
 *
 * Runs all different functions at the same time and awaits for all to be finished, then returns
 * a list of all those items or null if they fail. However Unit is often used.
 */
@Deprecated(
    "This blocks with runBlocking, and should not be used inside a suspended context",
    replaceWith = ReplaceWith("runAllAsync(transforms)", "com.lagradost.cloudstream3.runAllAsync"),
    level = DeprecationLevel.ERROR
)
@Throws(CancellationException::class)
fun <R> argamap(
    vararg transforms: suspend () -> R,
) : List<R?> = runBlocking {
    // Audit-27 (Sedang): argamap fanned out unbounded.
    val semaphore = Semaphore(AMAP_MAX_CONCURRENT)
    transforms.map {
        async {
            semaphore.withPermit {
            try {
                it.invoke()
            } catch (e: TimeoutCancellationException) {
                // An inner timeout fails this item, not the batch
                // (audit sesi 15 #3).
                logError(e)
                null
            } catch (e: CancellationException) {
                // Fork fix (audit #31): cancellation is not an error.
                throw e
            } catch (e: Exception) {
                logError(e)
                null
            }
            }
        }
    }.map { it.await() }
}

/**
 * Runs all different functions at the same time and awaits for all to be finished, then returns
 * a list of all those items or null if they fail. However Unit is often used.
 */
@Throws(CancellationException::class)
suspend fun <R> runAllAsync(
    vararg transforms: suspend () -> R,
) : List<R?> = coroutineScope {
    ensureActive()
    if (amapDepth() >= AMAP_MAX_PARALLEL_DEPTH) {
        return@coroutineScope transforms.map { fn ->
            try {
                fn.invoke()
            } catch (e: TimeoutCancellationException) {
                logError(e)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
                null
            }
        }
    }
    // Audit-24 #40: same bound as amap.
    val (semaphore, depth) = amapSemaphore()
    transforms.map { fn ->
        async(depth) { semaphore.withPermit {
            try {
                fn.invoke()
            } catch (e: TimeoutCancellationException) {
                logError(e)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
                null
            }
        } }
    }.map { it.await() }
}

/** amap with stronger cancellation guarantee, aka will only return when each job is joined */
@OptIn(DelicateCoroutinesApi::class)
@InternalAPI
@Throws
suspend fun <A, B> Collection<A>.cmap(f: suspend (A) -> B): List<B> =
    with(CoroutineScope(currentCoroutineContext())) {
        if (amapDepth() >= AMAP_MAX_PARALLEL_DEPTH) {
            return@with map { f(it) }
        }
        // Audit-24 #40: bounded like amap, chunked spawn.
        val (semaphore, depth) = amapSemaphore()
        chunked(64).flatMap { chunk ->
        chunk.map { async(depth) { semaphore.withPermit { f(it) } } }.map { deferred ->
            // 2. Await all jobs without throwing, and join if canceled
            try {
                Result.success(deferred.await())
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    deferred.join()
                }
                Result.failure(e)
            } catch (t : Throwable) {
                Result.failure(t)
            }
            // 3. Throw if something goes wrong
        }.map { it.getOrThrow() }
        }
    }