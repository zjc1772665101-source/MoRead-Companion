package com.mozhi.reader.ai.acp.transport

import com.mozhi.reader.ai.acp.protocol.AcpHttpException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ResumableAcpTransportTest {
    private class FakeSocket(
        override val supportsBridgeResumeV1: Boolean = true,
        override val resumeToken: String? = "tok-1",
        override val resumeAttached: Boolean = false,
        private val connectError: Throwable? = null,
        var onConnectComplete: (suspend () -> Unit)? = null
    ) : AcpTransport {
        val frames = Channel<String>(Channel.UNLIMITED)
        val eventsCh = Channel<AcpTransportEvent>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()
        override val incomingFrames = frames.receiveAsFlow()
        override val events = eventsCh.receiveAsFlow()
        override var isOpen = false
        var closeCode: Int? = null
        var closedCount: Int = 0
        override suspend fun connect() {
            if (connectError != null) throw connectError
            isOpen = true
            eventsCh.trySend(AcpTransportEvent.Opened)
            onConnectComplete?.invoke()
        }
        override suspend fun send(text: String) {
            check(isOpen) { "closed" }
            sent += text
        }
        override suspend fun close(code: Int, reason: String) {
            closedCount++
            closeCode = code
            isOpen = false
            frames.close()
            eventsCh.trySend(AcpTransportEvent.Closed(code, reason))
            eventsCh.close()
        }
        fun dropAbnormally() {
            isOpen = false
            frames.close()
            eventsCh.trySend(AcpTransportEvent.Failed("drop"))
            eventsCh.close()
        }
    }

    @Test fun reattachesRotatesTokenBuffersControlFrameAndPreservesSeq() = runTest {
        val sockets = mutableListOf<FakeSocket>()
        val calls = mutableListOf<Triple<Boolean, String?, Long>>()
        val transport = ResumableAcpTransport(
            backgroundScope,
            socketFactory = { enable, token, seq ->
                calls += Triple(enable, token, seq)
                val next = if (enable) FakeSocket(resumeToken = "tok-1")
                else FakeSocket(resumeToken = "tok-2", resumeAttached = true)
                sockets += next
                next
            },
            backoffsMs = listOf(100L, 200L)
        )
        val seenEvents = mutableListOf<AcpTransportEvent>()
        val seenFrames = mutableListOf<String>()
        val evJob = launch(UnconfinedTestDispatcher(testScheduler)) { transport.events.collect { seenEvents += it } }
        val frJob = launch(UnconfinedTestDispatcher(testScheduler)) { transport.incomingFrames.collect { seenFrames += it } }

        transport.connect()
        sockets[0].frames.trySend("f1")
        runCurrent()
        assertEquals(listOf("f1"), seenFrames)
        assertEquals(1L, transport.receivedFrameSeq)

        sockets[0].dropAbnormally()
        runCurrent()
        assertTrue(seenEvents.any { it is AcpTransportEvent.Reconnecting })
        // Send a cancel/permission frame during reconnect window.
        transport.send("queued-ctrl")
        transport.nudgeReconnect()
        runCurrent()

        assertEquals(Triple(false, "tok-1", 1L), calls[1])
        assertEquals("tok-2", transport.resumeToken)
        assertEquals(listOf("queued-ctrl"), sockets[1].sent)
        assertTrue(seenEvents.contains(AcpTransportEvent.Resumed))

        sockets[1].frames.trySend("f2")
        runCurrent()
        assertEquals(listOf("f1", "f2"), seenFrames)
        assertEquals(2L, transport.receivedFrameSeq)

        transport.close(1000, "client_close")
        runCurrent()
        assertEquals(1000, sockets[1].closeCode)
        evJob.cancel(); frJob.cancel()
    }

    @Test fun stopsImmediatelyOn410AndNeverRetries() = runTest {
        var attempts = 0
        val first = FakeSocket(resumeToken = "tok-1")
        val transport = ResumableAcpTransport(
            backgroundScope,
            socketFactory = { enable, _, _ ->
                attempts++
                if (enable) first else FakeSocket(connectError = AcpHttpException(410))
            },
            backoffsMs = listOf(10L, 20L, 30L)
        )
        val seenEvents = mutableListOf<AcpTransportEvent>()
        val evJob = launch(UnconfinedTestDispatcher(testScheduler)) { transport.events.collect { seenEvents += it } }
        transport.connect()
        first.dropAbnormally()
        runCurrent()
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(seenEvents.last() is AcpTransportEvent.Failed)
        evJob.cancel()
    }

    @Test fun drainsTailFramesBeforeReconnectAndKeepsUnsentQueueAcrossRetry() = runTest {
        class FlakySocket(
            override val resumeToken: String?,
            override val resumeAttached: Boolean,
            private val failOnSendIndex: Int? = null
        ) : AcpTransport {
            val frames = Channel<String>(Channel.UNLIMITED)
            val eventsCh = Channel<AcpTransportEvent>(Channel.UNLIMITED)
            val sent = mutableListOf<String>()
            var sendCount = 0
            override val supportsBridgeResumeV1 = true
            override val incomingFrames = frames.receiveAsFlow()
            override val events = eventsCh.receiveAsFlow()
            override var isOpen = false
            override suspend fun connect() { isOpen = true; eventsCh.trySend(AcpTransportEvent.Opened) }
            override suspend fun send(text: String) {
                sendCount++
                if (failOnSendIndex == sendCount) throw IllegalStateException("drop mid drain")
                sent += text
            }
            override suspend fun close(code: Int, reason: String) { isOpen = false; frames.close(); eventsCh.close() }
            fun dropWithTail(vararg tail: String) {
                tail.forEach { frames.trySend(it) }
                isOpen = false
                frames.close()
                eventsCh.trySend(AcpTransportEvent.Failed("drop"))
                eventsCh.close()
            }
        }

        val first = FlakySocket("tok-1", false)
        val second = FlakySocket("tok-2", true, failOnSendIndex = 2)
        val third = FlakySocket("tok-3", true)
        var step = 0
        val seqSeenOnConnect = mutableListOf<Long>()
        val tokenSeenOnConnect = mutableListOf<String?>()
        val transport = ResumableAcpTransport(
            backgroundScope,
            socketFactory = { enable, token, seq ->
                tokenSeenOnConnect += token
                seqSeenOnConnect += seq
                when (step++) {
                    0 -> first
                    1 -> second
                    else -> third
                }
            },
            backoffsMs = listOf(10L, 10L)
        )
        val received = mutableListOf<String>()
        val frJob = launch(UnconfinedTestDispatcher(testScheduler)) { transport.incomingFrames.collect { received += it } }
        transport.connect()
        first.dropWithTail("tail-1", "tail-2")
        runCurrent()
        assertEquals(listOf("tail-1", "tail-2"), received)
        assertEquals(2L, transport.receivedFrameSeq)

        transport.send("q1")
        transport.send("q2")
        transport.nudgeReconnect()
        advanceTimeBy(10L)
        runCurrent()
        assertEquals("tok-1", tokenSeenOnConnect[1])
        assertEquals(2L, seqSeenOnConnect[1])
        assertEquals(listOf("q1"), second.sent)
        // q2 failed mid-drain on second; third must retry with rotated tok-2 in FIFO order.
        transport.nudgeReconnect()
        advanceTimeBy(10L)
        runCurrent()
        assertEquals("tok-2", tokenSeenOnConnect[2])
        assertEquals(listOf("q2"), third.sent)
        transport.close(1000, "done")
        frJob.cancel()
    }

    @Test fun gracefulRemoteCloseAndExhaustedReconnectPreserveAlreadyQueuedTailFrames() = runTest {
        val socket = FakeSocket(resumeToken = "tok-1")
        val transport = ResumableAcpTransport(
            backgroundScope,
            socketFactory = { _, _, _ -> socket },
            backoffsMs = emptyList()
        )
        transport.connect()
        socket.frames.trySend("tail-a")
        socket.frames.trySend("tail-b")
        socket.isOpen = false
        socket.frames.close()
        socket.eventsCh.trySend(AcpTransportEvent.Closed(1000, "normal"))
        socket.eventsCh.close()
        runCurrent()

        val received = mutableListOf<String>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            transport.incomingFrames.collect { received += it }
        }
        runCurrent()
        assertEquals(listOf("tail-a", "tail-b"), received)
        collectJob.cancel()
    }

    @Test fun staleReconnectFinallyDoesNotClearNextReconnectEpoch() = runTest {
        val s0 = FakeSocket(resumeToken = "tok-0")
        val s1 = FakeSocket(resumeToken = "tok-1", resumeAttached = true)
        val s2 = FakeSocket(resumeToken = "tok-2", resumeAttached = true)
        var step = 0
        val eventsSeen = mutableListOf<AcpTransportEvent>()
        val transport = ResumableAcpTransport(
            backgroundScope,
            socketFactory = { _, _, _ ->
                when (step++) {
                    0 -> s0
                    1 -> s1
                    else -> s2
                }
            },
            backoffsMs = listOf(100L, 100L)
        )
        val evJob = launch(UnconfinedTestDispatcher(testScheduler)) { transport.events.collect { eventsSeen += it } }
        transport.connect()
        s0.dropAbnormally()
        runCurrent()
        transport.nudgeReconnect()
        advanceTimeBy(100L)
        runCurrent()
        // Immediately drop s1 so a second reconnect epoch starts right away.
        s1.dropAbnormally()
        runCurrent()
        assertTrue(eventsSeen.any { it is AcpTransportEvent.Reconnecting })
        // Second reconnect must still respond to nudgeReconnect and complete cleanly.
        transport.nudgeReconnect()
        advanceTimeBy(100L)
        runCurrent()
        assertEquals("tok-2", transport.resumeToken)
        assertTrue(eventsSeen.count { it is AcpTransportEvent.Resumed } == 2)
        transport.close(1000, "done")
        evJob.cancel()
    }

    @Test fun rapidDropWithConcurrentNudgeAndCloseKeepsEpochConsistency() = runTest {
        var idx = 0
        val sockets = List(4) { FakeSocket(resumeToken = "tok-$it", resumeAttached = true) }
        val eventsSeen = mutableListOf<AcpTransportEvent>()
        val transport = ResumableAcpTransport(
            backgroundScope,
            socketFactory = { _, _, _ -> sockets[idx++.coerceAtMost(sockets.lastIndex)] },
            backoffsMs = listOf(50L, 50L, 50L)
        )
        val evJob = launch(UnconfinedTestDispatcher(testScheduler)) { transport.events.collect { eventsSeen += it } }
        transport.connect()
        sockets[0].dropAbnormally()
        runCurrent()
        // Concurrent nudges and immediate drops across multiple epochs should not break closing or state.
        transport.nudgeReconnect()
        transport.nudgeReconnect()
        advanceTimeBy(50L)
        runCurrent()
        sockets[1].dropAbnormally()
        runCurrent()
        transport.nudgeReconnect()
        advanceTimeBy(50L)
        runCurrent()
        assertEquals("tok-2", transport.resumeToken)
        transport.close(1000, "done")
        assertFalse(transport.isOpen)
        evJob.cancel()
    }

    @Test fun closeDuringReconnectHandshakeClosesNewSocketWithoutResumedEvent() = runTest {
        val s0 = FakeSocket(resumeToken = "tok-0")
        val s1 = FakeSocket(resumeToken = "tok-1", resumeAttached = true)
        var step = 0
        val eventsSeen = mutableListOf<AcpTransportEvent>()
        lateinit var transport: ResumableAcpTransport
        s1.onConnectComplete = {
            transport.close(1000, "race")
        }
        transport = ResumableAcpTransport(
            backgroundScope,
            socketFactory = { _, _, _ -> if (step++ == 0) s0 else s1 },
            backoffsMs = listOf(50L)
        )
        val evJob = launch(UnconfinedTestDispatcher(testScheduler)) { transport.events.collect { eventsSeen += it } }
        transport.connect()
        s0.dropAbnormally()
        runCurrent()
        transport.nudgeReconnect()
        advanceTimeBy(50L)
        runCurrent()

        assertFalse(transport.isOpen)
        assertTrue("Expected reconnecting socket to be closed", s1.closedCount >= 1)
        assertTrue("Must not emit Resumed after close", eventsSeen.none { it is AcpTransportEvent.Resumed })
        evJob.cancel()
    }
}
