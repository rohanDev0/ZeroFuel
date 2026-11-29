package com.music.zenith.playback

import com.music.zenith.playback.audio.AudioBlock
import kotlin.math.roundToInt

private const val COMB_DAMP = 0.35f
private const val ALLPASS_GAIN = 0.5f
private const val WET_SCALE = 0.5f
private const val RAMP_MS = 80f

private val COMB_DELAYS_MS = floatArrayOf(29.7f, 37.1f, 41.1f, 43.7f)
private val COMB_FEEDBACK = floatArrayOf(0.78f, 0.80f, 0.82f, 0.84f)
private val ALLPASS_DELAYS_MS = floatArrayOf(5.0f, 1.7f)

/**
 * Small Schroeder reverb: four damped combs into two allpasses per channel.
 *
 * It runs inside [com.music.zenith.playback.audio.DspChain] on the same Float32
 * blocks as the other effects, so the app does not need an audio-session effect
 * (which OEM mixers routinely swallow) and no fixed-point round trip is added.
 * All state is per channel and self-bypasses when the switch is off: with the
 * mix at zero the block is left byte-identical, so bit-exact output elsewhere in
 * the chain is unaffected.
 *
 * [amount] is the UI percentage, 0 dry through 100 normal wet to 200 extra wet.
 * The wet signal is scaled down before summing so 200% stays inside the range
 * the loudness limiter downstream can catch without hard clipping.
 */
class ReverbProcessor {

    @Volatile
    var enabled: Boolean = false

    @Volatile
    var amount: Int = 100

    private var sampleRate = 0
    private var channelCount = 0
    private var combs: Array<Array<Comb>> = emptyArray()
    private var allpasses: Array<Array<Allpass>> = emptyArray()
    private var mix = 0f
    private var snapMix = true

    fun setTuning(enabled: Boolean, amount: Int) {
        this.enabled = enabled
        this.amount = amount.coerceIn(0, 200)
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        if (
            sampleRate == this.sampleRate &&
            channelCount == this.channelCount &&
            combs.isNotEmpty()
        ) return
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        if (sampleRate <= 0 || channelCount <= 0) {
            combs = emptyArray()
            allpasses = emptyArray()
            return
        }
        combs = Array(channelCount) { channel ->
            Array(COMB_DELAYS_MS.size) { i ->
                Comb(
                    delaySamplesFor(sampleRate, COMB_DELAYS_MS[i]),
                    COMB_FEEDBACK[i],
                )
            }
        }
        allpasses = Array(channelCount) {
            Array(ALLPASS_DELAYS_MS.size) { i ->
                Allpass(delaySamplesFor(sampleRate, ALLPASS_DELAYS_MS[i]), ALLPASS_GAIN)
            }
        }
        flush()
    }

    /** Processes interleaved Float32 samples in place, preserving headroom. */
    fun process(block: AudioBlock) {
        if (block.frameCount == 0 || combs.isEmpty()) return
        val channels = minOf(channelCount, block.channelCount)
        if (channels == 0) return

        val target = if (enabled) amount / 100f else 0f
        if (snapMix) {
            mix = target
            snapMix = false
        }
        if (mix == 0f && target == 0f) return

        val step = 1f / maxOf(1f, sampleRate * RAMP_MS / 1000f)
        val samples = block.samples
        var index = 0
        repeat(block.frameCount) {
            for (channel in 0 until channels) {
                val dry = samples[index]
                var wet = 0f
                val channelCombs = combs[channel]
                for (comb in channelCombs) wet += comb.process(dry)
                wet /= channelCombs.size
                for (allpass in allpasses[channel]) wet = allpass.process(wet)

                if (mix < target) mix = minOf(target, mix + step)
                else if (mix > target) mix = maxOf(target, mix - step)

                samples[index] = dry + wet * mix * WET_SCALE
                index++
            }
            // A block with more channels than configured still advances by its
            // own stride; the extra channels are left untouched.
            index += block.channelCount - channels
        }
    }

    /** Clears the tails on seek or stream boundary and makes the mix jump. */
    fun flush() {
        for (channel in combs) for (comb in channel) comb.flush()
        for (channel in allpasses) for (allpass in channel) allpass.flush()
        mix = 0f
        snapMix = true
    }

    fun reset() {
        combs = emptyArray()
        allpasses = emptyArray()
        sampleRate = 0
        channelCount = 0
        mix = 0f
        snapMix = true
    }

    private fun delaySamplesFor(sampleRate: Int, ms: Float): Int =
        (sampleRate * ms / 1000f).roundToInt().coerceAtLeast(1)

    /** Damped feedback comb: the lowpass keeps repeated tails from getting harsh. */
    private class Comb(delaySamples: Int, private val feedback: Float) {
        private val buffer = FloatArray(delaySamples)
        private var index = 0
        private var lp = 0f

        fun process(input: Float): Float {
            val delayed = buffer[index]
            lp += COMB_DAMP * (delayed - lp)
            buffer[index] = input + lp * feedback
            if (++index >= buffer.size) index = 0
            return delayed
        }

        fun flush() {
            buffer.fill(0f)
            index = 0
            lp = 0f
        }
    }

    private class Allpass(delaySamples: Int, private val gain: Float) {
        private val buffer = FloatArray(delaySamples)
        private var index = 0

        fun process(input: Float): Float {
            val delayed = buffer[index]
            val out = delayed - gain * input
            buffer[index] = input + gain * out
            if (++index >= buffer.size) index = 0
            return out
        }

        fun flush() {
            buffer.fill(0f)
            index = 0
        }
    }
}
