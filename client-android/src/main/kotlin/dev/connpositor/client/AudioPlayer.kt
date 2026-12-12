package dev.connpositor.client

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import java.util.ArrayDeque
import kotlin.concurrent.thread

/**
 * Pieces of sound waiting to be played, kept short: when more than [maxMs] waits (the network
 * delivered a burst after a stall), the oldest pieces go until [targetMs] is left, so the sound
 * stays close to the picture instead of drifting behind.
 */
class JitterBuffer(private val bytesPerMs: Int, private val maxMs: Int = 200, private val targetMs: Int = 60) {
    private val queue = ArrayDeque<ByteArray>()
    private var queued = 0
    var dropped = 0
        private set

    @Synchronized
    fun add(piece: ByteArray) {
        queue.addLast(piece)
        queued += piece.size
        if (queued > maxMs * bytesPerMs) {
            while (queued > targetMs * bytesPerMs && queue.size > 1) {
                queued -= queue.removeFirst().size
                dropped++
            }
        }
        (this as Object).notifyAll()
    }

    /** The next piece, waiting up to [waitMs] for one. */
    @Synchronized
    fun take(waitMs: Long): ByteArray? {
        if (queue.isEmpty()) (this as Object).wait(waitMs)
        val p = queue.pollFirst() ?: return null
        queued -= p.size
        return p
    }

    @Synchronized
    fun queuedMs(): Int = queued / bytesPerMs
}

/** Plays the laptop's sound (16-bit PCM) through Android's low-latency audio output. */
class AudioPlayer(sampleRate: Int, channels: Int) {
    private val buffer = JitterBuffer(sampleRate * channels * 2 / 1000)
    @Volatile private var running = true
    private val track: AudioTrack

    init {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(0)
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min, sampleRate * channels * 2 * 80 / 1000))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .apply { if (Build.VERSION.SDK_INT >= 26) setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) }
            .build()
        track.play()
        thread(name = "audio-player", isDaemon = true) {
            while (running) {
                val piece = buffer.take(100) ?: continue
                if (running) track.write(piece, 0, piece.size)
            }
        }
    }

    fun write(data: ByteArray) {
        if (running) buffer.add(data)
    }

    fun release() {
        running = false
        runCatching { track.pause(); track.flush(); track.stop() }
        runCatching { track.release() }
    }
}
