package io.github.ccch1mneyyy.dsh_app.runtime

/**
 * Collects completion callbacks for one in-flight runtime install.
 *
 * Requests with different [dropKept] semantics are rejected rather than silently changing
 * the destructive policy of an operation that has already started.
 */
internal class InstallRequestCallbacks {
    private var activeDropKept: Boolean? = null
    private val callbacks = mutableListOf<(Throwable?) -> Unit>()

    @Synchronized
    fun begin(dropKept: Boolean, callback: (Throwable?) -> Unit) {
        check(activeDropKept == null && callbacks.isEmpty()) { "an install request is already active" }
        activeDropKept = dropKept
        callbacks += callback
    }

    @Synchronized
    fun join(dropKept: Boolean, callback: (Throwable?) -> Unit): Throwable? {
        val active = activeDropKept
        if (active == null || callbacks.isEmpty()) {
            return IllegalStateException("install is active without a pending completion callback")
        }
        if (active != dropKept) {
            return IllegalStateException("an install with a different keep-data policy is already running")
        }
        callbacks += callback
        return null
    }

    @Synchronized
    fun finish(): List<(Throwable?) -> Unit> {
        val pending = callbacks.toList()
        callbacks.clear()
        activeDropKept = null
        return pending
    }
}
