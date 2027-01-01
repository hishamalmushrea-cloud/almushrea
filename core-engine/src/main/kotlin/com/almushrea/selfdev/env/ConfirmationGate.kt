package com.almushrea.selfdev.env

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Per-call user-confirmation gate for dangerous external-environment tools.
 *
 * Flow: [awaitApproval] registers a pending request, invokes [onRequested] (the
 * Android shell posts a notification with Approve/Deny actions), then blocks the
 * calling thread until the user decides or the timeout elapses. Timeout = denied
 * (fail-closed). Decisions arrive via [resolve] from notification actions.
 *
 * Pure JVM (java.util.concurrent only) so the whole confirmation state machine —
 * approve, deny, timeout, unknown-id resolve — unit-tests on desktop.
 */
class ConfirmationGate {

    private class Pending {
        val latch = CountDownLatch(1)

        @Volatile
        var approved: Boolean = false
    }

    private val pending = ConcurrentHashMap<String, Pending>()

    /**
     * Registers [requestId], runs [onRequested] (surface the prompt), then waits up
     * to [timeoutMs] for [resolve]. Returns true only on an explicit approve.
     */
    fun awaitApproval(
        requestId: String,
        timeoutMs: Long,
        onRequested: () -> Unit
    ): Boolean {
        val entry = Pending()
        pending[requestId] = entry
        try {
            onRequested()
            entry.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return entry.approved
        } finally {
            pending.remove(requestId)
        }
    }

    /** Records a user decision. Unknown/expired ids are ignored (returns false). */
    fun resolve(requestId: String, approved: Boolean): Boolean {
        val entry = pending.remove(requestId) ?: return false
        entry.approved = approved
        entry.latch.countDown()
        return true
    }

    fun pendingIds(): Set<String> = pending.keys.toSet()
}
