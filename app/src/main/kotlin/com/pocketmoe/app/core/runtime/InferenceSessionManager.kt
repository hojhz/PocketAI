package com.pocketmoe.app.core.runtime

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes native session loading and close jobs outside of Fragment
 * lifecycle code so prewarm/fallback/keep-alive paths cannot race.
 */
class InferenceSessionManager {
    private val lifecycleMutex = Mutex()
    private val closeLock = Any()
    private var lastCloseJob: Job? = null

    suspend fun <T> withLifecycle(block: suspend () -> T): T =
        lifecycleMutex.withLock {
            awaitClosed()
            block()
        }

    suspend fun awaitClosed() {
        while (true) {
            val pending = synchronized(closeLock) { lastCloseJob }
            if (pending == null || pending.isCompleted) return
            pending.join()
        }
    }

    fun enqueueClose(scope: CoroutineScope, old: RuntimeSession): Job {
        val created = synchronized(closeLock) {
            val previous = lastCloseJob
            scope.launch {
                previous?.join()
                try {
                    old.close()
                } catch (t: Throwable) {
                    Log.e(TAG, "关闭推理会话失败", t)
                }
            }.also { lastCloseJob = it }
        }
        return created
    }

    private companion object {
        const val TAG = "InferenceSessionManager"
    }
}
