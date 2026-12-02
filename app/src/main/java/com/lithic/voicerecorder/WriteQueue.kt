package com.lithic.voicerecorder

import java.io.IOException

/**
 * Jobs that write a file, run one after another, in the order given, on a thread of its own, so
 * that whoever hands them over doesn't wait for the disk. A caller waits only while
 * [maxQueuedBytes] are still to be written: when the disk can't keep up at all, holding more
 * would only run memory out. The first job to fail ends the writing (the rest are passed over,
 * since what follows a hole is no use), and what went wrong is thrown to whoever asks next.
 *
 * @param name the thread's name.
 * @param maxQueuedBytes how many bytes may wait to be written before [submit] waits; one job
 *   larger than that is still taken, when nothing else waits.
 */
internal class WriteQueue(name: String, private val maxQueuedBytes: Long) {

    private class Job(val bytes: Long, val run: () -> Unit)

    private val lock = Object()
    private val jobs = ArrayDeque<Job>()
    /** Bytes handed over and not yet written (the job running included). */
    private var queuedBytes = 0L
    private var failure: Throwable? = null
    /** No more jobs will come: the thread ends once the queue is empty. */
    private var finished = false

    private val thread = Thread(::run, name).apply {
        // Never what keeps a process (or a test run) alive.
        isDaemon = true
        start()
    }

    /**
     * Runs [job], which writes [bytes] bytes (0 for one that writes none: a push to the disk), after
     * every job before it. Throws what failed, if a job has; waits while the queue is full.
     */
    fun submit(bytes: Long, job: () -> Unit) = synchronized(lock) {
        check(!finished) { "written to after the end" }
        while (failure == null && queuedBytes > 0 && queuedBytes + bytes > maxQueuedBytes) lock.wait()
        rethrowLocked()
        jobs.addLast(Job(bytes, job))
        queuedBytes += bytes
        lock.notifyAll()
    }

    /** Throws what failed, if a job has: the writing has ended. */
    fun rethrow() = synchronized(lock) { rethrowLocked() }

    /** No more jobs: the thread ends once those given have run. Calls after the first do nothing. */
    fun finish() = synchronized(lock) {
        finished = true
        lock.notifyAll()
    }

    /**
     * Waits for the thread to end, after [finish]; then throws what failed, if a job did. An
     * interrupt doesn't cut the wait short, since the caller goes on to touch the file the jobs
     * write (to finish or close it): it is kept, for the caller to see once the thread has ended.
     */
    fun await() {
        synchronized(lock) { check(finished) { "waiting for a queue that wasn't finished" } }
        var interrupted = false
        while (thread.isAlive) {
            try {
                thread.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        rethrow()
    }

    private fun rethrowLocked() {
        // A new exception each time, so each caller's trace says where it was; the cause is the
        // job's own, its message what the user is shown (a full disk, say).
        failure?.let { throw IOException(it.message ?: it.toString(), it) }
    }

    private fun run() {
        try {
            while (true) {
                val job = synchronized(lock) {
                    while (jobs.isEmpty() && !finished) lock.wait()
                    jobs.removeFirstOrNull() ?: return
                }
                try {
                    if (synchronized(lock) { failure == null }) job.run()
                } catch (t: Throwable) {
                    synchronized(lock) { if (failure == null) failure = t }
                } finally {
                    synchronized(lock) {
                        queuedBytes -= job.bytes
                        lock.notifyAll()
                    }
                }
            }
        } catch (t: Throwable) {
            // Interrupted, or out of memory: nothing more is written, and the take hears why.
            synchronized(lock) {
                if (failure == null) failure = t
                lock.notifyAll()
            }
        }
    }
}
