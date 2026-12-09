package org.peerunlock.android

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

// Called on the main thread. Only the current job for a row can publish a result.
internal class StatusChecks(private val scope: CoroutineScope) {
    private val slots = Semaphore(4)
    private val jobs = mutableMapOf<String, Job>()
    private val labels = mutableStateMapOf<String, String>()

    operator fun get(key: String) = labels[key]

    fun record(key: String, label: String?) {
        jobs.remove(key)?.cancel()
        if (label == null) labels.remove(key) else labels[key] = label
    }

    fun refresh(key: String, failure: (Exception) -> String, status: suspend () -> String) {
        record(key, "Checking…")
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            try {
                val result = slots.withPermit { status() }
                if (jobs[key] === owner) labels[key] = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (jobs[key] === owner) {
                    val message = failure(e)
                    if (jobs[key] === owner) labels[key] = message
                }
            } finally {
                jobs.remove(key, owner)
            }
        }
        jobs[key] = job
        job.start()
    }

    fun clear() {
        val pending = jobs.values.toList()
        jobs.clear()
        pending.forEach { it.cancel() }
        labels.clear()
    }
}
