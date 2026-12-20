package com.mihon.common.preference

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface PreferenceData<T> {

    fun key(): String

    fun get(): T

    fun set(value: T)

    fun isSet(): Boolean

    fun delete()

    fun defaultValue(): T

    fun changes(): Flow<T>

    fun stateIn(scope: CoroutineScope): StateFlow<T>

}


operator fun <T> PreferenceData<Set<T>>.plusAssign(item: T) {
    set(get() + item)
}

operator fun <T> PreferenceData<Set<T>>.plusAssign(items: Iterable<T>) {
    set(get() + items)
}

operator fun <T> PreferenceData<Set<T>>.minusAssign(item: T) {
    set(get() - item)
}

fun PreferenceData<Boolean>.toggle(): Boolean {
    set(!get())
    return get()
}
