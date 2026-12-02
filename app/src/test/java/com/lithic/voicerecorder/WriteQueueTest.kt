package com.lithic.voicerecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WriteQueueTest {

    companion object {
        /** A queue that deadlocks fails its test, rather than hanging the whole run. */
        private const val TIMEOUT_MS = 20_000L
    }

    private fun millis(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000L
    }

    @Test(timeout = TIMEOUT_MS)
    fun anInterruptedWaitStillWaitsForTheWritingToEnd() {
        // Whoever waits goes on to finish or close the file: not while a job still writes it.
        val q = WriteQueue("test", maxQueuedBytes = 1_000)
        val stall = CountDownLatch(1)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        q.submit(100) { stall.await(); done.set(true) }
        q.finish()
        val waiter = Thread.currentThread()
        kotlin.concurrent.thread(isDaemon = true) {
            Thread.sleep(200)
            waiter.interrupt()
            Thread.sleep(200)
            stall.countDown()
        }
        q.await()
        assertTrue("the job had ended", done.get())
        assertTrue("the interrupt kept for the caller", Thread.interrupted())
    }

    @Test(timeout = TIMEOUT_MS)
    fun aStalledDiskDoesNotHoldUpWhoeverHandsOverTheBytes() {
        val q = WriteQueue("test", maxQueuedBytes = 1_000)
        // The disk stalls (a slow card, a push to it) until let go: by itself after a while, should
        // a hand-over have waited for it.
        val stall = CountDownLatch(1)
        val cameBack = java.util.concurrent.atomic.AtomicBoolean(false)
        kotlin.concurrent.thread(isDaemon = true) {
            Thread.sleep(2_000)
            cameBack.set(true)
            stall.countDown()
        }
        val written = Collections.synchronizedList(ArrayList<Int>())
        q.submit(100) { stall.await(); written.add(1) }
        q.submit(100) { written.add(2) }
        q.submit(0) { written.add(3) }
        // ...and whoever hands the bytes over doesn't wait for it.
        assertTrue("handed over while the disk stalled", !cameBack.get())
        stall.countDown()
        q.finish()
        q.await()
        assertEquals(listOf(1, 2, 3), written)
    }

    @Test(timeout = TIMEOUT_MS)
    fun aCallerWaitsOnlyOnceTheQueueIsFull() {
        val q = WriteQueue("test", maxQueuedBytes = 100)
        q.submit(60) { Thread.sleep(400) }
        // 60 + 60 is past 100: this one waits for the first to be written.
        val waited = millis { q.submit(60) {} }
        assertTrue("$waited ms", waited >= 300)
        // One job larger than the whole queue is still taken, once nothing else waits.
        q.submit(500) {}
        q.finish()
        q.await()
    }

    @Test(timeout = TIMEOUT_MS)
    fun jobsRunInTheOrderGiven() {
        val q = WriteQueue("test", maxQueuedBytes = 1_000)
        val order = Collections.synchronizedList(ArrayList<Int>())
        for (i in 0 until 50) q.submit(10) { order.add(i) }
        q.finish()
        q.await()
        assertEquals((0 until 50).toList(), order)
    }

    @Test(timeout = TIMEOUT_MS)
    fun aFailureEndsTheWritingAndIsThrownToTheNextCaller() {
        val q = WriteQueue("test", maxQueuedBytes = 1_000)
        val ran = Collections.synchronizedList(ArrayList<Int>())
        val go = CountDownLatch(1)
        q.submit(10) {
            go.await(5, TimeUnit.SECONDS)
            throw IOException("No space left on device")
        }
        q.submit(10) { ran.add(1) } // after a hole: not written
        go.countDown()
        // The next sample's write hears of it.
        val deadline = System.currentTimeMillis() + 5_000
        var thrown: Throwable? = null
        while (thrown == null && System.currentTimeMillis() < deadline) {
            thrown = runCatching { q.submit(10) {} }.exceptionOrNull()
            if (thrown == null) Thread.sleep(10)
        }
        assertTrue(thrown is IOException)
        assertEquals("No space left on device", thrown!!.message)
        q.finish()
        try {
            q.await()
            fail("await should throw what failed")
        } catch (e: IOException) {
            assertEquals("No space left on device", e.message)
        }
        assertTrue(ran.isEmpty())
    }
}
