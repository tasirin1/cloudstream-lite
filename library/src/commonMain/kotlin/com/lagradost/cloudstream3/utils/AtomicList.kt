package com.lagradost.cloudstream3.utils

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * A thread-safe list backed by [SynchronizedObject].
 *
 * For iteration, wrap block in [withLock] to hold the lock for the duration:
 *   list.withLock { list.forEach { ... } }
 */
open class AtomicList<T> internal constructor(
    private val delegate: List<T>,
    @Suppress("UNUSED_PARAMETER") owned: Boolean,
) : List<T>, SynchronizedObject() {

    // Audit-30 C#5: the caller's list was aliased as the
    // delegate, so mutating it afterwards changed this
    // "thread-safe" list outside the lock (and could throw
    // ConcurrentModificationException inside synchronized
    // reads). The public constructor copies; the internal
    // one is for AtomicMutableList, which passes a list it
    // created and shares with the base on purpose.
    constructor(delegate: List<T> = emptyList()) :
        this(delegate.toList(), owned = true)

    fun <R> withLock(block: () -> R): R = synchronized(this) { block() }

    fun filter(predicate: (T) -> Boolean): AtomicList<T> = synchronized(this) { AtomicList(delegate.filter(predicate)) }
    fun distinctBy(selector: (T) -> Any?): AtomicList<T> = synchronized(this) { AtomicList(delegate.distinctBy(selector)) }

    override val size: Int get() = synchronized(this) { delegate.size }
    override fun isEmpty(): Boolean = synchronized(this) { delegate.isEmpty() }
    override fun contains(element: T): Boolean = synchronized(this) { delegate.contains(element) }
    override fun containsAll(elements: Collection<T>): Boolean = synchronized(this) { delegate.containsAll(elements) }
    override fun get(index: Int): T = synchronized(this) { delegate[index] }
    override fun indexOf(element: T): Int = synchronized(this) { delegate.indexOf(element) }
    override fun lastIndexOf(element: T): Int = synchronized(this) { delegate.lastIndexOf(element) }

    // Audit-25 #40: iterators and subList used to expose the
    // live delegate unsynchronized — a concurrent mutation
    // during iteration threw ConcurrentModificationException
    // despite the "thread-safe" contract, and a subList was a
    // write-through view of the internals. All three now work
    // on a snapshot taken under the lock.
    override fun iterator(): Iterator<T> =
        synchronized(this) { delegate.toList() }.iterator()
    override fun listIterator(): ListIterator<T> =
        synchronized(this) { delegate.toList() }.listIterator()
    override fun listIterator(index: Int): ListIterator<T> =
        synchronized(this) { delegate.toList() }.listIterator(index)
    override fun subList(fromIndex: Int, toIndex: Int): List<T> =
        synchronized(this) { delegate.subList(fromIndex, toIndex).toList() }

    // Audit-25 #40: List equality/hashCode/toString were the
    // identity defaults, so two AtomicLists with the same
    // contents never compared equal.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is List<*>) return false
        val snapshot = synchronized(this) { delegate.toList() }
        return snapshot == other.toList()
    }

    override fun hashCode(): Int =
        synchronized(this) { delegate.toList() }.hashCode()

    override fun toString(): String =
        synchronized(this) { delegate.toList() }.toString()

    operator fun plus(element: T): AtomicList<T> = synchronized(this) { AtomicList(delegate + element) }
    operator fun plus(elements: Collection<T>): AtomicList<T> = synchronized(this) { AtomicList(delegate + elements) }
}

class AtomicMutableList<T> private constructor(
    private val mutableDelegate: MutableList<T>,
    @Suppress("UNUSED_PARAMETER") owned: Boolean,
) : AtomicList<T>(mutableDelegate, owned = true), MutableList<T> {

    constructor() : this(mutableListOf<T>(), owned = true)

    constructor(
        mutableDelegate: MutableList<T>,
    ) : this(mutableDelegate.toMutableList(), owned = true)

    override fun add(element: T): Boolean = synchronized(this) { mutableDelegate.add(element) }
    override fun add(index: Int, element: T) = synchronized(this) { mutableDelegate.add(index, element) }
    override fun addAll(elements: Collection<T>): Boolean = synchronized(this) { mutableDelegate.addAll(elements) }
    override fun addAll(index: Int, elements: Collection<T>): Boolean = synchronized(this) { mutableDelegate.addAll(index, elements) }
    override fun remove(element: T): Boolean = synchronized(this) { mutableDelegate.remove(element) }
    override fun removeAt(index: Int): T = synchronized(this) { mutableDelegate.removeAt(index) }
    override fun removeAll(elements: Collection<T>): Boolean = synchronized(this) { mutableDelegate.removeAll(elements) }
    override fun retainAll(elements: Collection<T>): Boolean = synchronized(this) { mutableDelegate.retainAll(elements) }
    override fun set(index: Int, element: T): T = synchronized(this) { mutableDelegate.set(index, element) }
    override fun clear() = synchronized(this) { mutableDelegate.clear() }

    // Audit-25 #40: snapshot semantics like the base class —
    // mutating the returned iterator/subList does not write
    // through to this list.
    override fun iterator(): MutableIterator<T> =
        synchronized(this) { mutableDelegate.toMutableList() }.iterator()
    override fun listIterator(): MutableListIterator<T> =
        synchronized(this) { mutableDelegate.toMutableList() }.listIterator()
    override fun listIterator(index: Int): MutableListIterator<T> =
        synchronized(this) { mutableDelegate.toMutableList() }.listIterator(index)
    override fun subList(fromIndex: Int, toIndex: Int): MutableList<T> =
        synchronized(this) {
            mutableDelegate.subList(fromIndex, toIndex).toMutableList()
        }
}
