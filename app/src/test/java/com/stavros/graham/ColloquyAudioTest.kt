package com.stavros.graham

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeColloquyAudioSink(
    override val bufferSizeBytes: Int,
) : ColloquyAudioSink {
    val output = ByteArrayOutputStream()
    val writeSizes = mutableListOf<Int>()
    val discardRemainPaused = mutableListOf<Boolean>()
    val requestedSpeeds = mutableListOf<Float>()
    var headFrames = 0L
    var pauseCalls = 0
    var resumeCalls = 0
    var releaseCalls = 0
    var acceptSpeed = true
    var failWrites = false
    var zeroWriteRemaining = 0
    var maximumWriteBytes: Int? = null

    override fun write(bytes: ByteArray, offset: Int, length: Int): Int {
        if (failWrites) return -1
        if (zeroWriteRemaining > 0) {
            zeroWriteRemaining--
            return 0
        }
        val count = minOf(length, maximumWriteBytes ?: length)
        output.write(bytes, offset, count)
        writeSizes.add(count)
        return count
    }

    override fun playbackHeadFrames(): Long = headFrames

    override fun pause() {
        pauseCalls++
    }

    override fun resume() {
        resumeCalls++
    }

    override fun discardBuffered(remainPaused: Boolean) {
        discardRemainPaused.add(remainPaused)
    }

    override fun setSpeechSpeed(speed: Float): Boolean {
        requestedSpeeds.add(speed)
        return acceptSpeed
    }

    override fun release() {
        releaseCalls++
    }

    fun advanceHead(frames: Long) {
        headFrames += frames
    }
}

private class FakeSpeechDetector : ColloquySpeechDetector {
    val transitions = mutableListOf<ColloquySpeechTransition?>()
    var resetCount = 0
    var releaseCount = 0
    var lastSamples: FloatArray? = null

    override fun process(samples: FloatArray): ColloquySpeechTransition? {
        lastSamples = samples.copyOf()
        if (transitions.isEmpty()) return null
        return transitions.removeAt(0)
    }

    override fun reset() {
        resetCount++
    }

    override fun release() {
        releaseCount++
    }
}

private fun syntheticPcm(byteCount: Int, seed: Int = 0): ByteArray =
    ByteArray(byteCount) { index -> ((index * 7 + seed) and 0xFF).toByte() }

private fun pumpUntilIdle(
    engine: ColloquyPlaybackEngine,
    maximumCalls: Int = 10_000,
): List<ColloquyPlaybackEvent> {
    val events = mutableListOf<ColloquyPlaybackEvent>()
    var calls = 0
    while (calls < maximumCalls) {
        val outcome = engine.pump()
        events.addAll(outcome.events)
        calls++
        if (!outcome.wrote) return events
    }
    throw AssertionError("Playback pump did not settle")
}

private fun progress(
    segment: Int,
    playedMilliseconds: Long,
    finished: Boolean,
): ColloquyPlaybackEvent.Progress =
    ColloquyPlaybackEvent.Progress(segment, playedMilliseconds, finished)

class ColloquyAudioTest {
    @Test
    fun streams24KhzPcmInSlicesAndReportsActualProgressAndFinish() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)
        val pcm = syntheticPcm(4800)

        assertTrue(engine.segmentStart(1, 1).isEmpty())
        assertTrue(engine.addAudio(1, pcm).isEmpty())
        assertTrue(pumpUntilIdle(engine).isEmpty())

        assertArrayEquals(pcm, sink.output.toByteArray())
        assertTrue(sink.writeSizes.size > 1)
        assertTrue(sink.writeSizes.all { size -> size <= 480 })

        assertEquals(listOf(progress(1, 0, false)), engine.poll(nowMillis = 0))

        sink.advanceHead(1200)
        assertTrue(engine.poll(nowMillis = 100).isEmpty())
        assertEquals(listOf(progress(1, 50, false)), engine.poll(nowMillis = 200))

        assertTrue(engine.segmentEnd(1).isEmpty())
        pumpUntilIdle(engine)
        sink.advanceHead(1200)
        assertEquals(listOf(progress(1, 100, true)), engine.poll(nowMillis = 201))
        assertFalse(engine.hasActiveReply())
    }

    @Test
    fun countsResumesAndPausesOutputBeforeSpeechStarted() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)
        val pcm = syntheticPcm(960)

        engine.segmentStart(1, 1)
        engine.addAudio(1, pcm)
        assertTrue(engine.pump().wrote)
        val writtenBeforePause = sink.output.toByteArray().size

        assertTrue(engine.pauseForSpeech())
        assertEquals(1, sink.pauseCalls)
        assertFalse(engine.pump().wrote)
        assertEquals(writtenBeforePause, sink.output.toByteArray().size)

        assertTrue(engine.pauseForSpeech())
        assertEquals(2, sink.pauseCalls)
        assertTrue(engine.resume().isEmpty())
        assertEquals(0, sink.resumeCalls)
        assertFalse(engine.pump().wrote)

        assertTrue(engine.resume().isEmpty())
        assertEquals(1, sink.resumeCalls)
        assertTrue(engine.pump().wrote)
        pumpUntilIdle(engine)
        assertArrayEquals(pcm, sink.output.toByteArray())
    }

    @Test
    fun finishesEmptySegmentsImmediatelyEvenWhilePaused() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        assertTrue(engine.pauseForSpeech())
        engine.segmentStart(1, 1)
        assertEquals(listOf(progress(1, 0, true)), engine.segmentEnd(1))
        assertEquals(0, sink.output.toByteArray().size)
        assertFalse(engine.hasActiveReply())

        engine.segmentStart(1, 2)
        assertEquals(listOf(progress(2, 0, true)), engine.segmentEnd(2))
        assertTrue(engine.resume().isEmpty())
        assertEquals(1, sink.resumeCalls)
    }

    @Test
    fun cancellationWatermarkDropsLateFramesAndFlushesOutput() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(960))
        assertTrue(engine.pump().wrote)
        engine.segmentStart(1, 2)
        engine.addAudio(2, syntheticPcm(480))

        assertTrue(engine.cancel(2).isEmpty())
        assertEquals(listOf(false), sink.discardRemainPaused)
        val outputAfterCancel = sink.output.toByteArray().size

        assertTrue(engine.addAudio(1, syntheticPcm(480)).isEmpty())
        assertTrue(engine.segmentStart(1, 2).isEmpty())
        assertTrue(engine.segmentEnd(1).isEmpty())
        assertFalse(engine.pump().wrote)
        assertEquals(outputAfterCancel, sink.output.toByteArray().size)
        assertTrue(engine.poll(nowMillis = 1_000).isEmpty())

        assertTrue(engine.cancel(1).isEmpty())
        assertTrue(engine.segmentStart(1, 2).isEmpty())

        engine.segmentStart(1, 3)
        engine.addAudio(3, syntheticPcm(480))
        assertTrue(engine.pump().wrote)
        assertTrue(engine.pauseForSpeech())
        assertTrue(engine.cancel(3).isEmpty())
        assertEquals(listOf(false, true), sink.discardRemainPaused)
        assertTrue(engine.poll(nowMillis = 2_000).isEmpty())
        assertTrue(engine.resume().isEmpty())
    }

    @Test
    fun headsetNextSilencesCurrentReplyAndLaterSegmentsOfThatTurn() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(4800))
        pumpUntilIdle(engine)
        sink.advanceHead(1200)

        val outcome = engine.silenceCurrentReply()
        assertTrue(outcome.silenced)
        assertEquals(listOf(progress(1, 50, true)), outcome.events)
        assertEquals(listOf(false), sink.discardRemainPaused)
        val outputAfterSilence = sink.output.toByteArray().size

        assertTrue(engine.addAudio(1, syntheticPcm(480)).isEmpty())
        assertTrue(engine.segmentEnd(1).isEmpty())
        assertFalse(engine.pump().wrote)
        assertTrue(engine.poll(nowMillis = 1_000).isEmpty())
        assertEquals(outputAfterSilence, sink.output.toByteArray().size)
        assertFalse(engine.hasActiveReply())

        engine.segmentStart(1, 2)
        assertTrue(engine.addAudio(2, syntheticPcm(480)).isEmpty())
        assertFalse(engine.pump().wrote)
        assertEquals(listOf(progress(2, 0, true)), engine.segmentEnd(2))
        assertTrue(engine.poll(nowMillis = 1_100).isEmpty())

        engine.segmentStart(2, 3)
        engine.addAudio(3, syntheticPcm(480))
        assertTrue(engine.pump().wrote)
        assertTrue(engine.segmentEnd(3).isEmpty())
        sink.advanceHead(240)
        assertEquals(listOf(progress(3, 10, true)), engine.poll(nowMillis = 2_000))
    }

    @Test
    fun neverFinishesAnOrdinarySegmentBeforeSegmentEndWhenPlaybackCatchesUp() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(480))
        pumpUntilIdle(engine)
        sink.advanceHead(240)

        assertEquals(listOf(progress(1, 10, false)), engine.poll(nowMillis = 0))
        assertTrue(engine.hasActiveReply())
        assertTrue(engine.poll(nowMillis = 10_000).isEmpty())
        assertTrue(engine.hasActiveReply())

        assertTrue(engine.segmentEnd(1).isEmpty())
        assertEquals(listOf(progress(1, 10, true)), engine.poll(nowMillis = 10_001))
        assertFalse(engine.hasActiveReply())
    }

    @Test
    fun headsetNextSilencesTheTurnBeingPlayedLeavingLaterQueuedTurnAudible() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(480))
        assertTrue(engine.pump().wrote)
        engine.segmentStart(2, 2)
        engine.addAudio(2, syntheticPcm(480))

        val outcome = engine.silenceCurrentReply()

        assertTrue(outcome.silenced)
        assertEquals(listOf(progress(1, 0, true)), outcome.events)
        assertEquals(listOf(false), sink.discardRemainPaused)
        assertTrue(engine.hasActiveReply())
        assertEquals(480, sink.output.toByteArray().size)

        assertTrue(engine.segmentEnd(1).isEmpty())
        assertTrue(pumpUntilIdle(engine).isEmpty())
        assertEquals(960, sink.output.toByteArray().size)
        assertTrue(engine.segmentEnd(2).isEmpty())
        sink.advanceHead(240)
        assertEquals(listOf(progress(2, 10, true)), engine.poll(nowMillis = 0))
        assertFalse(engine.hasActiveReply())
    }

    @Test
    fun headsetNextSilencesTheCurrentTurnWithoutDiscardingAnEarlierQueuedTurn() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(2, 2)
        engine.addAudio(2, syntheticPcm(480))
        pumpUntilIdle(engine)
        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(480))

        val outcome = engine.silenceCurrentReply()

        assertTrue(outcome.silenced)
        assertEquals(listOf(progress(2, 0, true)), outcome.events)
        assertEquals(listOf(false), sink.discardRemainPaused)
        assertTrue(engine.hasActiveReply())
        assertTrue(pumpUntilIdle(engine).isEmpty())
        assertEquals(960, sink.output.toByteArray().size)
        assertTrue(engine.segmentEnd(1).isEmpty())
        sink.advanceHead(240)
        assertEquals(listOf(progress(1, 10, true)), engine.poll(nowMillis = 0))
    }

    @Test
    fun zeroWriteBackpressureRetriesWithoutFailureAndRetainsPendingAudio() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)
        val pcm = syntheticPcm(480)

        engine.segmentStart(1, 1)
        engine.addAudio(1, pcm)
        sink.zeroWriteRemaining = 1
        val blocked = engine.pump()
        assertFalse(blocked.wrote)
        assertTrue(blocked.events.isEmpty())
        assertEquals(0, sink.output.toByteArray().size)

        val resumed = engine.pump()
        assertTrue(resumed.wrote)
        assertTrue(resumed.events.isEmpty())
        assertArrayEquals(pcm, sink.output.toByteArray())
        assertTrue(engine.hasActiveReply())

        assertTrue(engine.segmentEnd(1).isEmpty())
        sink.zeroWriteRemaining = 1
        val paddingBlocked = engine.pump()
        assertFalse(paddingBlocked.wrote)
        assertTrue(paddingBlocked.events.isEmpty())
        assertEquals(pcm.size, sink.output.toByteArray().size)
        assertTrue(pumpUntilIdle(engine).isEmpty())
        assertTrue(sink.output.toByteArray().size > pcm.size)
    }

    @Test
    fun partialNonBlockingWritesArePreservedInOrder() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)
        val pcm = syntheticPcm(960)
        sink.maximumWriteBytes = 200

        engine.segmentStart(1, 1)
        engine.addAudio(1, pcm)
        assertTrue(pumpUntilIdle(engine).isEmpty())
        assertArrayEquals(pcm, sink.output.toByteArray())
        assertTrue(sink.writeSizes.all { size -> size <= 200 })
    }

    @Test
    fun silencingWhilePausedKeepsThePauseInEffect() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(960))
        assertTrue(engine.pump().wrote)
        assertTrue(engine.pauseForSpeech())

        val outcome = engine.silenceCurrentReply()
        assertTrue(outcome.silenced)
        assertEquals(listOf(progress(1, 0, true)), outcome.events)
        assertEquals(listOf(true), sink.discardRemainPaused)

        assertTrue(engine.resume().isEmpty())
        assertEquals(1, sink.resumeCalls)
    }

    @Test
    fun pausesPlaybackDelaysFinishUntilResume() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(960))
        assertTrue(engine.pump().wrote)
        assertTrue(engine.segmentEnd(1).isEmpty())
        pumpUntilIdle(engine)
        sink.advanceHead(240)

        assertEquals(listOf(progress(1, 10, false)), engine.poll(nowMillis = 0))
        assertTrue(engine.pauseForSpeech())
        assertTrue(engine.poll(nowMillis = 5_000).isEmpty())
        assertTrue(engine.resume().isEmpty())
        sink.advanceHead(240)
        assertEquals(listOf(progress(1, 20, true)), engine.poll(nowMillis = 5_010))
    }

    @Test
    fun playbackHeadStallFailsWithoutFinishedProgress() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(960))
        pumpUntilIdle(engine)
        assertTrue(engine.segmentEnd(1).isEmpty())
        pumpUntilIdle(engine)

        assertEquals(listOf(progress(1, 0, false)), engine.poll(nowMillis = 0))
        assertTrue(engine.poll(nowMillis = 999).isEmpty())
        val failure = engine.poll(nowMillis = 1_000)
        assertEquals(
            listOf(ColloquyPlaybackEvent.Error("The audio output stopped responding")),
            failure,
        )
        assertTrue(failure.filterIsInstance<ColloquyPlaybackEvent.Progress>().isEmpty())
        assertFalse(engine.hasActiveReply())
        assertEquals(listOf(true), sink.discardRemainPaused)
        assertFalse(engine.pump().wrote)
        assertTrue(engine.poll(nowMillis = 2_000).isEmpty())
        assertTrue(engine.segmentStart(1, 2).isEmpty())
    }

    @Test
    fun paddingBackpressureStallFailsWithoutFinishedProgress() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(480))
        pumpUntilIdle(engine)
        assertTrue(engine.segmentEnd(1).isEmpty())
        sink.zeroWriteRemaining = 1_000
        assertFalse(engine.pump().wrote)

        assertEquals(listOf(progress(1, 0, false)), engine.poll(nowMillis = 0))
        assertTrue(engine.poll(nowMillis = 999).isEmpty())
        val failure = engine.poll(nowMillis = 1_000)
        assertEquals(
            listOf(ColloquyPlaybackEvent.Error("The audio output stopped responding")),
            failure,
        )
        assertTrue(failure.filterIsInstance<ColloquyPlaybackEvent.Progress>().isEmpty())
        assertFalse(engine.hasActiveReply())
        assertEquals(listOf(true), sink.discardRemainPaused)
    }

    @Test
    fun permanentZeroWritesFailPlaybackAfterTimeout() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(960))
        sink.zeroWriteRemaining = 1_000_000
        val blocked = engine.pump()
        assertFalse(blocked.wrote)
        assertTrue(blocked.events.isEmpty())

        assertTrue(engine.poll(nowMillis = 0).isEmpty())
        assertTrue(engine.poll(nowMillis = 999).isEmpty())
        val failure = engine.poll(nowMillis = 1_000)
        assertEquals(
            listOf(ColloquyPlaybackEvent.Error("The audio output stopped responding")),
            failure,
        )
        assertTrue(failure.filterIsInstance<ColloquyPlaybackEvent.Progress>().isEmpty())
        assertFalse(engine.hasActiveReply())
        assertEquals(listOf(true), sink.discardRemainPaused)
        assertFalse(engine.pump().wrote)
        assertTrue(engine.poll(nowMillis = 2_000).isEmpty())
    }

    @Test
    fun pauseExcludesTimeFromPermanentZeroWriteTimeout() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(960))
        sink.zeroWriteRemaining = 1_000_000
        assertFalse(engine.pump().wrote)
        assertTrue(engine.poll(nowMillis = 0).isEmpty())
        assertTrue(engine.poll(nowMillis = 900).isEmpty())

        assertTrue(engine.pauseForSpeech())
        assertTrue(engine.poll(nowMillis = 5_000).isEmpty())
        assertTrue(engine.resume().isEmpty())
        assertFalse(engine.pump().wrote)
        assertTrue(engine.poll(nowMillis = 10_001).isEmpty())
        assertTrue(engine.poll(nowMillis = 10_999).isEmpty())
        assertEquals(
            listOf(ColloquyPlaybackEvent.Error("The audio output stopped responding")),
            engine.poll(nowMillis = 11_001),
        )
        assertFalse(engine.hasActiveReply())
    }

    @Test
    fun pauseBetweenPollsExcludesHeadStallTimeout() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(480))
        pumpUntilIdle(engine)
        assertTrue(engine.segmentEnd(1).isEmpty())
        pumpUntilIdle(engine)

        assertEquals(listOf(progress(1, 0, false)), engine.poll(nowMillis = 0))
        assertTrue(engine.pauseForSpeech())
        assertTrue(engine.resume().isEmpty())
        assertTrue(engine.poll(nowMillis = 5_000).isEmpty())
        assertTrue(engine.poll(nowMillis = 5_999).isEmpty())
        assertEquals(
            listOf(ColloquyPlaybackEvent.Error("The audio output stopped responding")),
            engine.poll(nowMillis = 6_000),
        )
        assertFalse(engine.hasActiveReply())
    }

    @Test
    fun writeFailureFailsPlaybackWithoutFinishedProgress() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(480))
        sink.failWrites = true
        val outcome = engine.pump()

        assertFalse(outcome.wrote)
        assertEquals(
            listOf(ColloquyPlaybackEvent.Error("The audio track refused the reply")),
            outcome.events,
        )
        assertTrue(outcome.events.filterIsInstance<ColloquyPlaybackEvent.Progress>().isEmpty())
        assertFalse(engine.hasActiveReply())
        assertEquals(listOf(true), sink.discardRemainPaused)
        assertFalse(engine.pump().wrote)
        assertTrue(engine.poll(nowMillis = 0).isEmpty())
        assertTrue(engine.segmentStart(1, 2).isEmpty())
    }

    @Test
    fun changesPlaybackSpeedAndReportsRefusal() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        assertTrue(engine.setSpeechSpeed(1.3f).isEmpty())
        sink.acceptSpeed = false
        assertEquals(
            listOf(ColloquyPlaybackEvent.Error("The audio output refused the speech speed")),
            engine.setSpeechSpeed(1.5f),
        )
        assertEquals(listOf(1.3f, 1.5f), sink.requestedSpeeds)
    }

    @Test
    fun releaseStopsPlaybackAndIgnoresLateFrames() {
        val sink = FakeColloquyAudioSink(bufferSizeBytes = 4800)
        val engine = ColloquyPlaybackEngine(sink, speechSpeed = 1.0f)

        engine.segmentStart(1, 1)
        engine.addAudio(1, syntheticPcm(960))
        assertTrue(engine.pump().wrote)
        val outputBeforeRelease = sink.output.toByteArray().size

        engine.release()
        assertEquals(1, sink.releaseCalls)
        engine.release()
        assertEquals(1, sink.releaseCalls)

        assertTrue(engine.segmentStart(1, 2).isEmpty())
        assertTrue(engine.addAudio(2, syntheticPcm(480)).isEmpty())
        assertTrue(engine.segmentEnd(1).isEmpty())
        assertTrue(engine.cancel(2).isEmpty())
        assertTrue(engine.resume().isEmpty())
        assertFalse(engine.pauseForSpeech())
        assertFalse(engine.hasActiveReply())
        assertFalse(engine.pump().wrote)
        assertTrue(engine.poll(nowMillis = 10_000).isEmpty())
        val outcome = engine.silenceCurrentReply()
        assertFalse(outcome.silenced)
        assertTrue(outcome.events.isEmpty())
        assertEquals(outputBeforeRelease, sink.output.toByteArray().size)
    }

    @Test
    fun captureSendsEveryFrameAndPausesBeforeSpeechStarted() {
        val detector = FakeSpeechDetector()
        detector.transitions.addAll(
            listOf(
                null,
                ColloquySpeechTransition.STARTED,
                null,
                ColloquySpeechTransition.ENDED,
                null,
            ),
        )
        val events = mutableListOf<String>()
        val frames = mutableListOf<ByteArray>()
        val engine = ColloquyCaptureEngine(
            detector = detector,
            onAudioFrame = { frame ->
                frames.add(frame)
                events.add("frame:${frame.size}")
                true
            },
            onPausePlayback = { events.add("pause") },
            onSpeechStarted = { events.add("speech.started") },
            onSpeechEnded = { events.add("speech.ended") },
        )
        val samples = shortArrayOf(0x0102, -1, 3, 4)

        repeat(5) { assertTrue(engine.process(samples, 2)) }

        assertEquals(5, frames.size)
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0xFF.toByte(), 0xFF.toByte()), frames[0])
        assertEquals(
            listOf(
                "frame:4",
                "pause",
                "speech.started",
                "frame:4",
                "frame:4",
                "frame:4",
                "speech.ended",
                "frame:4",
            ),
            events,
        )
        assertEquals(2, detector.lastSamples?.size)
        assertTrue(detector.lastSamples!![0] > 0f)
    }

    @Test
    fun captureStopsOnRejectedFrameAndFinishesOnce() {
        val detector = FakeSpeechDetector()
        detector.transitions.add(ColloquySpeechTransition.STARTED)
        val events = mutableListOf<String>()
        val engine = ColloquyCaptureEngine(
            detector = detector,
            onAudioFrame = {
                events.add("frame")
                false
            },
            onPausePlayback = { events.add("pause") },
            onSpeechStarted = { events.add("speech.started") },
            onSpeechEnded = { events.add("speech.ended") },
        )

        assertFalse(engine.process(shortArrayOf(1, 2), 2))
        assertEquals(listOf("pause", "speech.started", "frame"), events)

        engine.finish()
        engine.finish()
        assertEquals(listOf("pause", "speech.started", "frame", "speech.ended"), events)
        assertEquals(1, detector.resetCount)

        assertFalse(engine.process(shortArrayOf(1, 2), 2))
        assertEquals(listOf("pause", "speech.started", "frame", "speech.ended"), events)
    }

    @Test
    fun recordingLoopStopsOnceOnNegativeReadFailure() {
        val reads = ArrayDeque(listOf(512, -6, 512))
        var readCount = 0
        val processedCounts = mutableListOf<Int>()
        val result = runColloquyRecordingLoop(
            isRecording = { true },
            read = { _ ->
                readCount++
                reads.removeFirst()
            },
            onSamples = { _, count ->
                processedCounts.add(count)
                true
            },
        )

        assertEquals(ColloquyRecordingLoopResult.ReadFailed(-6), result)
        assertEquals(2, readCount)
        assertEquals(listOf(512), processedCounts)
    }

    @Test
    fun recordingLoopIgnoresNegativeReadDuringNormalTeardown() {
        var active = true
        val result = runColloquyRecordingLoop(
            isRecording = { active },
            read = { _ ->
                active = false
                -6
            },
            onSamples = { _, _ -> throw AssertionError("teardown samples must not be processed") },
        )

        assertEquals(ColloquyRecordingLoopResult.Stopped, result)
    }

    @Test
    fun recordingLoopContinuesAfterZeroReadAndStopsWhenFrameIsRejected() {
        val reads = ArrayDeque(listOf(0, 512, 512))
        val processedCounts = mutableListOf<Int>()
        val result = runColloquyRecordingLoop(
            isRecording = { true },
            read = { _ -> reads.removeFirst() },
            onSamples = { _, count ->
                processedCounts.add(count)
                false
            },
        )

        assertEquals(ColloquyRecordingLoopResult.FrameRejected, result)
        assertEquals(listOf(512), processedCounts)
    }

    @Test
    fun captureFinishWithoutSpeechOnlyResetsTheDetector() {
        val detector = FakeSpeechDetector()
        val events = mutableListOf<String>()
        val engine = ColloquyCaptureEngine(
            detector = detector,
            onAudioFrame = {
                events.add("frame")
                true
            },
            onPausePlayback = { events.add("pause") },
            onSpeechStarted = { events.add("speech.started") },
            onSpeechEnded = { events.add("speech.ended") },
        )

        engine.finish()

        assertTrue(events.isEmpty())
        assertEquals(1, detector.resetCount)
        assertTrue(detector.transitions.isEmpty())
    }
}
