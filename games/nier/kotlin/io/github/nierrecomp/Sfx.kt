package io.github.nierrecomp

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** Menu sounds, synthesised on the spot (short soft digital blips), so no audio files ship with the app. */
object Sfx {
    private const val SR = 22050
    private val tracks = arrayOfNulls<AudioTrack>(8)

    private fun synth(parts: List<Pair<Float, Int>>, gain: Float): ShortArray {
        val out = ArrayList<Short>()
        for ((f, ms) in parts) {
            val n = SR * ms / 1000
            for (i in 0 until n) {
                val t = i / SR.toFloat()
                val env = exp(-t * 32f) * min(1f, i / 36f)
                val w = sin(2 * PI * f * t) * 0.65 + sin(2 * PI * f * 2 * t) * 0.22 + sin(2 * PI * f * 3.01 * t) * 0.13
                val click = if (i < 14) (Math.random() - 0.5) * 0.5 else 0.0
                out.add(((w * env + click * env) * gain * 32767).toInt().coerceIn(-32767, 32767).toShort())
            }
        }
        return out.toShortArray()
    }

    private fun make(parts: List<Pair<Float, Int>>, gain: Float): AudioTrack? = try {
        val d = synth(parts, gain)
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(d.size * 2).build()
            .also { it.write(d, 0, d.size) }
    } catch (e: Exception) { null }

    fun init() {
        if (tracks[0] != null) return
        tracks[0] = make(listOf(1760f to 55), 0.32f)                  // move
        tracks[1] = make(listOf(1320f to 55, 1980f to 95), 0.36f)     // confirm
        tracks[2] = make(listOf(990f to 55, 660f to 95), 0.32f)       // back
        tracks[3] = make(listOf(880f to 50, 1175f to 85), 0.34f)      // select
        tracks[4] = make(listOf(784f to 38, 988f to 38, 1319f to 75), 0.30f)    // list opens
        tracks[5] = make(listOf(1397f to 38, 1397f to 38, 1865f to 80), 0.34f)  // list pick
        tracks[6] = make(listOf(2349f to 24), 0.22f)                            // slider step
        tracks[7] = make(listOf(1568f to 30, 1175f to 55), 0.28f)               // slider end
    }

    private fun play(i: Int) {
        try { tracks[i]?.let { it.stop(); it.reloadStaticData(); it.play() } } catch (e: Exception) { }
    }

    fun move() = play(0)
    fun ok() = play(1)
    fun back() = play(2)
    fun select() = play(3)
    fun popOpen() = play(4)
    fun popPick() = play(5)
    fun slide() = play(6)
    fun slideEdge() = play(7)

    fun release() {
        for (i in tracks.indices) { try { tracks[i]?.release() } catch (e: Exception) { }; tracks[i] = null }
    }
}
