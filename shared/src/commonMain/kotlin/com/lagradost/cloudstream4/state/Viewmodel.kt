package com.lagradost.cloudstream4.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

/**
 * Use with the DefaultStateContainer
 *
 * `X : ViewModel(), StateContainer<XState> by DefaultStateContainer(XState)`
 */
interface StateContainer<State> {
    val state: StateFlow<State>
    fun updateState(reducer: State.() -> State)
}

/**
 * Use with the DefaultEffectContainer
 *
 * `X : ViewModel(), EffectContainer<XEffect> by DefaultEffectContainer()`
 */
interface EffectContainer<Effect> {
    val effect: Flow<Effect>
    suspend fun postEffect(builder: () -> Effect)
}

/**
 * Use an interface on the viewmodel directly
 *
 * `X : ViewModel(), ActionHandler<XAction>`
 */
interface ActionHandler<Action> {
    fun onAction(action: Action)
}

/**
 * The default implementation of a state container to allow by delegate.
 *
 * All state should be updated with updateState + copy to allow atomic operations
 * */
class DefaultStateContainer<State>(initialState: State) : StateContainer<State> {
    private val _state = MutableStateFlow(initialState)
    override val state: StateFlow<State> = _state.asStateFlow()

    /** Do not do expensive operations in updateState, as this can get rerun twice or more if we have concurrent writers */
    override fun updateState(reducer: State.() -> State) {
        _state.update(reducer)
    }
}

/**
 * The default implementation of an effect container to allow by delegate
 * */
class DefaultEffectContainer<Effect> : EffectContainer<Effect> {
    private val _effect = Channel<Effect>() // To ensure events are sent
    override val effect: Flow<Effect> = _effect.receiveAsFlow()

    override suspend fun postEffect(builder: () -> Effect) {
        _effect.send(builder())
    }
}

/**
 * Observe the viewmodel EffectContainer in the UI on the Main thread for e.g. toasts
 * */
@Composable
fun <T> ObserveEffect(flow: Flow<T>, onEvent: (T) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(flow, lifecycleOwner.lifecycle) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            withContext(Dispatchers.Main.immediate) { // To ensure events are sent
                flow.collect(onEvent)
            }
        }
    }
}

/** Single active job, replacing the old job by cancellation if launched again */
data class SingleActiveQuery(
    val dispatcher: CoroutineDispatcher,
    private var job: Job? = null,
    private val mutex: Mutex = Mutex(),
) {
    // Audit-27: generation claimed under the mutex, but the
    // cancel+join of the previous job happens OUTSIDE it.
    // Joining while holding the mutex deadlocked whenever the
    // running block (or its cleanup) called launch()/cancel()
    // on this same query, and blocked every other caller for
    // the whole teardown. The generation makes a launch that
    // was superseded while joining drop itself instead of
    // overwriting the newer job.
    private var generation = 0

    suspend fun cancel() {
        val previous = mutex.withLock {
            generation++
            val old = job
            job = null
            old
        }
        previous?.cancel()
        previous?.join()
    }

    suspend fun launch(block: suspend CoroutineScope.() -> Unit) {
        val currentScope = CoroutineScope(currentCoroutineContext())
        val obj: suspend CoroutineScope.() -> Unit = {
            try {
                withContext(dispatcher) {
                    block()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Audit-27: do not swallow silently — a failed
                // repository/plugin update looked exactly like
                // success. Surface it in the log.
                println("SingleActiveQuery failed: $t")
            }
        }
        val (myGeneration, previous) = mutex.withLock {
            val old = job
            job = null
            ++generation to old
        }
        // A block re-launching its own query must not join
        // itself.
        if (previous != null && previous != currentCoroutineContext()[Job]) {
            previous.cancel()
            previous.join()
        }
        mutex.withLock {
            if (myGeneration == generation) {
                job = currentScope.launch(block = obj)
            }
        }
    }
}

/** Multiple active jobs with labels, cancelling the old job if a new one is launched with the same label */
data class MultiActiveQuery<T>(
    val dispatcher: CoroutineDispatcher,
    private val mutex: Mutex = Mutex(),
    private val queries: MutableMap<T, Job> = mutableMapOf()
) {

    suspend fun cancelOne(label: T, message: String? = null) {
        // Audit-24 #1: join OUTSIDE the mutex. The old job's
        // finally needs the same mutex (NonCancellable cleanup);
        // joining while holding it deadlocked permanently.
        val job = mutex.withLock { queries.remove(label) }
        if (job != null) {
            if (message != null) {
                job.cancel(message)
            } else {
                job.cancel()
            }
            job.join()
        }
    }

    suspend fun launch(label: T, block: suspend CoroutineScope.() -> Unit) {
        // Audit-23 #1: each query gets its OWN supervisor parented
        // to the caller's job, so cancelling e.g. viewModelScope
        // still stops the query (sesi 15 #13) without one launch
        // cancelling every other label. The shared-supervisor
        // version compared parents per launch, and since every
        // viewModelScope.launch caller has a different Job, each
        // new query cancelled all the others.
        val callerJob = currentCoroutineContext()[Job]
        val supervisor = SupervisorJob(callerJob)
        val currentScope =
            CoroutineScope(currentCoroutineContext() + supervisor)
        var self: Job? = null
        val obj: suspend CoroutineScope.() -> Unit = {
            try {
                withContext(dispatcher) {
                    block()
                }
            } catch (_: Throwable) {
            } finally {
                // NonCancellable: a cancelled query must still be
                // able to take the mutex and drop its own entry,
                // and only its own — a successor with the same
                // label must not be removed by the old job.
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (queries[label] === self) {
                            queries.remove(label)
                        }
                    }
                }
                // Audit-24 #29: an uncompleted supervisor stays
                // a child of the caller's job forever.
                supervisor.complete()
            }
        }

        // Audit-24 #1: cancel+join the previous job OUTSIDE the
        // mutex (its finally needs the mutex to clean up), then
        // register the new job under the mutex. A concurrent
        // launch for the same label may interleave; the last
        // registration wins and the loser's finally only removes
        // its own entry (identity check above).
        val previous = mutex.withLock { queries.remove(label) }
        if (previous != null) {
            previous.cancel()
            previous.join()
        }
        mutex.withLock {
            self = currentScope.launch(block = obj)
            queries[label] = self!!
        }
    }
}


/**
 * This interface is used to mark each item as unique no matter the content.
 *
 * For UI, we might have to display the item as a list
 * To do this we use a randomized uuid to act as a unique "key" to act as a cheap hash function.
 * */
interface UniqueItem {
    val uuid: Uuid
}

/**
 * Allows the use of `UniqueItem by NonCopyUniqueItem()` on regular classes by using `Uuid.random()`
 *
 * HOWEVER: This is different from using `: UniqueItem` on a data class, because a `.copy(...)` will
 * generate a ***New*** `randomUuid` as opposed to keeping the same `randomUuid`.
 *
 * For data classes the preferred behavior is almost always:
 * `override val randomUuid : Uuid = Uuid.random()` and `: UniqueItem`
 * */
data class NonCopyUniqueItem(override val uuid: Uuid = Uuid.random()) : UniqueItem