package com.lagradost.cloudstream3.utils

class Event<T> {
    private val observers = mutableSetOf<(T) -> Unit>()

    val size: Int get() = synchronized(observers) { observers.size }

    operator fun plusAssign(observer: (T) -> Unit) {
        synchronized(observers) {
            observers.add(observer)
        }
    }

    operator fun minusAssign(observer: (T) -> Unit) {
        synchronized(observers) {
            observers.remove(observer)
        }
    }

    operator fun invoke(value: T) {
        // Audit-26 #4: snapshot under the lock, invoke outside
        // it. Observers routinely add/remove themselves (or fire
        // nested events) from inside the callback — iterating
        // the live set under the lock threw
        // ConcurrentModificationException and let one slow or
        // throwing observer block every registration.
        val snapshot = synchronized(observers) { observers.toList() }
        for (observer in snapshot) {
            try {
                observer(value)
            } catch (t: Throwable) {
                // One broken observer must not starve the rest
                // (e.g. a UI listener throwing must not eat a
                // download Stop). Rethrow only fatal errors.
                if (t is Error) throw t
                android.util.Log.e("Event", "observer failed", t)
            }
        }
    }
}

class EmptyEvent {
    private val observers = mutableSetOf<Runnable>()

    val size: Int get() = synchronized(observers) { observers.size }

    operator fun plusAssign(observer: Runnable) {
        synchronized(observers) {
            observers.add(observer)
        }
    }

    operator fun minusAssign(observer: Runnable) {
        synchronized(observers) {
            observers.remove(observer)
        }
    }

    operator fun invoke() {
        // Audit-26 #4: see Event.invoke — snapshot, then invoke
        // outside the lock.
        val snapshot = synchronized(observers) { observers.toList() }
        for (observer in snapshot) {
            try {
                observer.run()
            } catch (t: Throwable) {
                if (t is Error) throw t
                android.util.Log.e("Event", "observer failed", t)
            }
        }
    }
}
