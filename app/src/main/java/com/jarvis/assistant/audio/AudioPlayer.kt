package com.jarvis.assistant.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AudioPlayer(
    private val onPlaybackStateChanged: (isPlaying: Boolean) -> Unit,
    private val onPlaybackAmplitude: (amplitude: Float) -> Unit
) {
    companion object {
        private const val TAG = "AudioPlayer"
        const val SAMPLE_RATE = 24000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    }

    private var audioTrack: AudioTrack? = null
    private val audioQueue = LinkedBlockingQueue<ByteArray>()
    private val isRunning = AtomicBoolean(false)
    private val isPlayingState = AtomicBoolean(false)
    private var playbackThread: Thread? = null

    @Volatile
    var currentAmplitude: Float = 0f
        private set

    init {
        initAudioTrack()
    }

    private fun initAudioTrack() {
        val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBufferSize <= 0) {
            Log.e(TAG, "Invalid AudioTrack minBufferSize: $minBufferSize")
            return
        }
        val bufferSize = maxOf(minBufferSize * 2, 9600)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(CHANNEL_CONFIG)
            .setEncoding(AUDIO_FORMAT)
            .build()

        var track = buildAudioTrack(attributes, format, bufferSize, lowLatency = true)
        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            Log.w(TAG, "Low-latency AudioTrack init failed; retrying standard AudioTrack")
            try {
                track?.release()
            } catch (_: Exception) {}
            track = buildAudioTrack(attributes, format, bufferSize, lowLatency = false)
        }

        if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
            audioTrack = track
        } else {
            Log.e(TAG, "AudioTrack failed to initialize")
            try {
                track?.release()
            } catch (_: Exception) {}
            audioTrack = null
        }
    }

    private fun buildAudioTrack(
        attributes: AudioAttributes,
        format: AudioFormat,
        bufferSize: Int,
        lowLatency: Boolean
    ): AudioTrack? {
        return try {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (lowLatency) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            builder.build()
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack.Builder error (lowLatency=$lowLatency): ${e.message}")
            null
        }
    }

    private fun recreateAudioTrack() {
        try {
            audioTrack?.let {
                if (it.state == AudioTrack.STATE_INITIALIZED && it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    it.pause()
                    it.flush()
                    it.stop()
                }
                it.release()
            }
        } catch (_: Exception) {}
        audioTrack = null
        initAudioTrack()
    }

    private val isTurnComplete = AtomicBoolean(false)

    fun notifyTurnComplete() {
        isTurnComplete.set(true)
    }

    fun start() {
        if (isRunning.get()) return
        isRunning.set(true)

        playbackThread = Thread {
            var silenceCounter = 0
            var framesWrittenInTurn = 0L
            while (isRunning.get()) {
                try {
                    // If not currently playing, wait for chunks and pre-buffer before starting AudioTrack.play()
                    if (!isPlayingState.get()) {
                        val firstChunk = audioQueue.poll(30, TimeUnit.MILLISECONDS)
                        if (firstChunk != null && firstChunk.isNotEmpty()) {
                            isTurnComplete.set(false)
                            framesWrittenInTurn = 0L

                            if (audioTrack == null || audioTrack?.state != AudioTrack.STATE_INITIALIZED) {
                                recreateAudioTrack()
                            }

                            var started = false
                            audioTrack?.let { track ->
                                if (track.state == AudioTrack.STATE_INITIALIZED) {
                                    try {
                                        if (track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                                            track.pause()
                                            track.flush()
                                            track.stop()
                                        } else {
                                            track.flush()
                                        }
                                    } catch (_: Exception) {}

                                    val firstWritten = writeChunkSafe(track, firstChunk)
                                    if (firstWritten > 0) {
                                        framesWrittenInTurn += (firstWritten / 2)
                                    }
                                    while (audioQueue.isNotEmpty()) {
                                        val next = audioQueue.poll() ?: break
                                        val nextWritten = writeChunkSafe(track, next)
                                        if (nextWritten > 0) {
                                            framesWrittenInTurn += (nextWritten / 2)
                                        }
                                    }
                                    try {
                                        audioTrack?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }?.play()
                                        started = true
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error calling play(): ${e.message}")
                                        recreateAudioTrack()
                                    }
                                }
                            }

                            if (started) {
                                silenceCounter = 0
                                isPlayingState.set(true)
                                val amplitude = AudioUtils.calculateRmsNormalized(firstChunk, firstChunk.size)
                                currentAmplitude = amplitude
                                onPlaybackStateChanged(true)
                                onPlaybackAmplitude(amplitude)
                            }
                        }
                        continue
                    }

                    // Currently playing: stream incoming chunks to the hardware AudioTrack
                    val chunk = audioQueue.poll(20, TimeUnit.MILLISECONDS)
                    if (chunk != null && chunk.isNotEmpty()) {
                        silenceCounter = 0
                        val amplitude = AudioUtils.calculateRmsNormalized(chunk, chunk.size)
                        currentAmplitude = amplitude
                        onPlaybackAmplitude(amplitude)

                        val track = audioTrack
                        if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                            val written = writeChunkSafe(track, chunk)
                            if (written > 0) {
                                framesWrittenInTurn += (written / 2)
                            }
                        } else {
                            recreateAudioTrack()
                            audioTrack?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }?.let { freshTrack ->
                                val written = writeChunkSafe(freshTrack, chunk)
                                if (written > 0) framesWrittenInTurn += (written / 2)
                                try {
                                    freshTrack.play()
                                } catch (_: Exception) {}
                            }
                        }
                    } else {
                        silenceCounter++
                        val track = audioTrack
                        val headPos = try {
                            if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                                track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            } else {
                                framesWrittenInTurn
                            }
                        } catch (_: Exception) {
                            framesWrittenInTurn
                        }

                        // Wait until hardware playback head drains written frames (plus minimal safety floor)
                        // or tolerates up to ~1200ms jitter if turnComplete hasn't arrived yet.
                        val hardwareDrained = headPos >= (framesWrittenInTurn - 240L).coerceAtLeast(0L)
                        val shouldFinish = (isTurnComplete.get() && ((hardwareDrained && silenceCounter >= 2) || silenceCounter >= 15)) ||
                            (silenceCounter >= 60)

                        if (shouldFinish && isPlayingState.get()) {
                            isPlayingState.set(false)
                            currentAmplitude = 0f
                            framesWrittenInTurn = 0L
                            try {
                                audioTrack?.let {
                                    if (it.state == AudioTrack.STATE_INITIALIZED && it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                        it.stop()
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Error stopping AudioTrack: ${e.message}")
                            }
                            onPlaybackStateChanged(false)
                            onPlaybackAmplitude(0f)
                        }
                    }
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "Error in playback worker: ${e.message}")
                }
            }
        }.apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun writeChunkSafe(track: AudioTrack, data: ByteArray): Int {
        val written = try {
            track.write(data, 0, data.size)
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack.write exception: ${e.message}")
            -1
        }
        if (written < 0) {
            Log.w(TAG, "AudioTrack.write failed ($written); recreating AudioTrack")
            recreateAudioTrack()
            val freshTrack = audioTrack
            if (freshTrack != null && freshTrack.state == AudioTrack.STATE_INITIALIZED) {
                return try {
                    freshTrack.play()
                    freshTrack.write(data, 0, data.size)
                } catch (e: Exception) {
                    Log.e(TAG, "Retry AudioTrack.write exception: ${e.message}")
                    -1
                }
            }
        }
        return written
    }

    fun enqueueAudio(pcmData: ByteArray) {
        if (pcmData.isNotEmpty()) {
            audioQueue.offer(pcmData)
        }
    }

    /**
     * Instantly flushes audio playback upon interruption.
     */
    fun flush() {
        audioQueue.clear()
        isTurnComplete.set(true)
        currentAmplitude = 0f
        try {
            audioTrack?.let {
                if (it.state == AudioTrack.STATE_INITIALIZED && it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    it.pause()
                    it.flush()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error flushing AudioTrack: ${e.message}")
        }
        if (isPlayingState.getAndSet(false)) {
            onPlaybackStateChanged(false)
            onPlaybackAmplitude(0f)
        }
    }

    fun isPlaying(): Boolean = isPlayingState.get()

    fun release() {
        isRunning.set(false)
        playbackThread?.interrupt()
        playbackThread = null
        audioQueue.clear()
        currentAmplitude = 0f

        try {
            audioTrack?.let {
                if (it.state == AudioTrack.STATE_INITIALIZED && it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    it.stop()
                }
                it.release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing AudioTrack: ${e.message}")
        } finally {
            audioTrack = null
        }
    }
}
