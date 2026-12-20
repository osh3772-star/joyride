package star.osh3772.musephone

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.sqrt

/** Microphone as 16 kHz mono PCM16 in 40 ms pieces. [onChunk] runs on the mic thread. */
class Mic(private val onChunk: (pcm: ByteArray, voiced: Boolean) -> Unit, private val onFail: (String) -> Unit) {
    @Volatile private var on = true

    fun start() { Thread({ loop() }, "musephone-mic").start() }
    fun stop() { on = false }

    @SuppressLint("MissingPermission") // checked by MainActivity before the fast lane can start
    private fun loop() {
        var rec: AudioRecord? = null
        var echo: AcousticEchoCanceler? = null
        try {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // The call source brings the platform's echo and noise processing with it.
            val r = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK * 4))
            rec = r
            if (r.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("not initialized")
            if (AcousticEchoCanceler.isAvailable()) {
                echo = AcousticEchoCanceler.create(r.audioSessionId)
                echo?.setEnabled(true)
            }
            r.startRecording()
            while (on) {
                val buf = ByteArray(CHUNK)
                var got = 0
                while (on && got < CHUNK) {
                    val n = r.read(buf, got, CHUNK - got)
                    if (n <= 0) throw IllegalStateException("read $n")
                    got += n
                }
                if (on) onChunk(buf, loud(buf))
            }
        } catch (e: Exception) {
            if (on) onFail("마이크를 열 수 없습니다(${e.message ?: e.javaClass.simpleName})")
        } finally {
            echo?.release()
            rec?.let { r -> runCatching { r.stop() }; r.release() }
        }
    }

    private fun loud(b: ByteArray): Boolean {
        var sum = 0.0
        for (i in 0 until b.size - 1 step 2) {
            val v = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)) / 32768.0
            sum += v * v
        }
        return sqrt(sum / (b.size / 2)) > 0.012
    }

    private companion object {
        const val RATE = 16_000
        const val CHUNK = 1280
    }
}

/** Plays 24 kHz mono PCM16 as it arrives. [flush] drops everything not yet heard (barge-in). */
class Speaker {
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var on = true
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(maxOf(9600, AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()

    fun start() { Thread({ loop() }, "musephone-speaker").start() }

    private fun loop() {
        try {
            track.play()
            while (on) {
                val pcm = queue.take()
                if (on && pcm.isNotEmpty()) track.write(pcm, 0, pcm.size)
            }
        } catch (_: Exception) {
            // Losing the voice does not stop the lane; the screen still shows what happens.
        } finally {
            track.release()
        }
    }

    fun play(pcm: ByteArray) { queue.offer(pcm) }

    fun flush() {
        queue.clear()
        runCatching { track.pause(); track.flush(); track.play() }
    }

    fun stop() {
        on = false
        queue.clear()
        runCatching { track.pause() }
        queue.offer(ByteArray(0)) // wakes the thread so it can release the track
    }

    private companion object { const val RATE = 24_000 }
}
