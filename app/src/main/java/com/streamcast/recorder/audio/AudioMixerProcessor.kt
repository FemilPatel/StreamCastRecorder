package com.streamcast.recorder.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Thread-safe circular PCM byte buffer that eliminates drop/repeat chopper artifacts
 * between asynchronous Mic and Playback AudioRecord threads.
 */
class PcmRingBuffer(capacityBytes: Int = 32768) {
    private val buffer = ByteArray(capacityBytes)
    private var readPos = 0
    private var writePos = 0
    private var available = 0
    private var primed = false
    private val primeThresholdBytes = 4096.coerceAtMost(capacityBytes / 2)

    @Synchronized
    fun write(src: ByteArray, length: Int) {
        if (length <= 0) return
        val cap = buffer.size
        val toWrite = length.coerceAtMost(cap)
        val srcOffset = length - toWrite

        // If buffer overflows, advance readPos to keep real-time alignment
        val overflow = (available + toWrite) - cap
        if (overflow > 0) {
            readPos = (readPos + overflow) % cap
            available -= overflow
        }

        val firstPart = (cap - writePos).coerceAtMost(toWrite)
        System.arraycopy(src, srcOffset, buffer, writePos, firstPart)
        val secondPart = toWrite - firstPart
        if (secondPart > 0) {
            System.arraycopy(src, srcOffset + firstPart, buffer, 0, secondPart)
        }
        writePos = (writePos + toWrite) % cap
        available += toWrite
        if (!primed && available >= primeThresholdBytes) {
            primed = true
        }
    }

    /**
     * Reads up to [length] bytes (even byte count) into [dst].
     * Returns actual byte count copied (0 if waiting for initial/re-primed jitter cushion).
     */
    @Synchronized
    fun read(dst: ByteArray, length: Int): Int {
        if (available < 2) {
            primed = false
            return 0
        }
        if (!primed) return 0
        val alignedReq = (length and 1.inv()).coerceAtMost(available and 1.inv())
        if (alignedReq <= 0) return 0

        val cap = buffer.size
        val firstPart = (cap - readPos).coerceAtMost(alignedReq)
        System.arraycopy(buffer, readPos, dst, 0, firstPart)
        val secondPart = alignedReq - firstPart
        if (secondPart > 0) {
            System.arraycopy(buffer, 0, dst, firstPart, secondPart)
        }
        readPos = (readPos + alignedReq) % cap
        available -= alignedReq
        if (available < 2) {
            // Re-prime cleanly on underrun instead of jittering partial frames
            primed = false
        }
        return alignedReq
    }

    @Synchronized
    fun clear() {
        readPos = 0
        writePos = 0
        available = 0
        primed = false
    }
}

/**
 * Lightweight Transposed Direct Form II biquad filter for real-time audio conditioning.
 */
private class BiquadFilter(
    private val b0: Float,
    private val b1: Float,
    private val b2: Float,
    private val a1: Float,
    private val a2: Float
) {
    private var z1 = 0f
    private var z2 = 0f

    fun process(x: Float): Float {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    companion object {
        fun highPass(sampleRate: Int, cutoffHz: Float, q: Float = 0.7071f): BiquadFilter {
            val w0 = 2.0 * PI * cutoffHz / sampleRate.toDouble()
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            return BiquadFilter(
                b0 = ((1.0 + cosW0) / 2.0 / a0).toFloat(),
                b1 = (-(1.0 + cosW0) / a0).toFloat(),
                b2 = ((1.0 + cosW0) / 2.0 / a0).toFloat(),
                a1 = (-2.0 * cosW0 / a0).toFloat(),
                a2 = ((1.0 - alpha) / a0).toFloat()
            )
        }

        fun highShelf(sampleRate: Int, freqHz: Float, gainDb: Float, slope: Float = 0.75f): BiquadFilter {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freqHz / sampleRate.toDouble()
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0)
            val sqrtA2Alpha = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) - (a - 1.0) * cosW0 + sqrtA2Alpha
            return BiquadFilter(
                b0 = (a * ((a + 1.0) + (a - 1.0) * cosW0 + sqrtA2Alpha) / a0).toFloat(),
                b1 = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0) / a0).toFloat(),
                b2 = (a * ((a + 1.0) + (a - 1.0) * cosW0 - sqrtA2Alpha) / a0).toFloat(),
                a1 = (2.0 * ((a - 1.0) - (a + 1.0) * cosW0) / a0).toFloat(),
                a2 = (((a + 1.0) - (a - 1.0) * cosW0 - sqrtA2Alpha) / a0).toFloat()
            )
        }
    }
}

/**
 * Real-time studio-grade PCM16 audio processor and mixer:
 * - 2nd-order 95 Hz high-pass + gentle +2.5 dB @ 2.8 kHz presence shelf on mic for clear voice
 * - Adaptive game loudness leveling so both loud FPS titles and quieter games sit consistently
 * - Smooth noise gate + wide-range AGC + smooth speech ducking with per-sample gain interpolation
 * - 32-sample lookahead envelope peak limiter (-1.0 dBFS ceiling) preventing harsh tanh/hard clipping
 */
class AudioMixerProcessor(sampleRate: Int = 48000) {

    private val micHpf1 = BiquadFilter.highPass(sampleRate, cutoffHz = 85f)
    private val micHpf2 = BiquadFilter.highPass(sampleRate, cutoffHz = 85f)
    private val micPresence = BiquadFilter.highShelf(sampleRate, freqHz = 2800f, gainDb = 2.5f)
    private val gameHpf = BiquadFilter.highPass(sampleRate, cutoffHz = 25f)

    // Smooth envelopes
    private var micGateEnv = 0.10f
    private var duckEnv = 0f
    private var micAgcGain = 1.40f
    private var gameAgcGain = 0.90f
    private var prevMicTotalGain = 0f
    private var prevGameTotalGain = 0.90f
    private var lastMicOutSample = 0f
    private var limiterGain = 1.0f

    // Reusable chunk scratch buffers (avoid per-frame allocations)
    private var micWork = FloatArray(2048)
    private var gameWork = FloatArray(2048)
    private var mixWork = FloatArray(2048)

    fun processAndMix(
        gamePcm: ByteArray,
        micPcm: ByteArray?,
        byteCount: Int,
        micBytesAvailable: Int,
        hasGameAudio: Boolean,
        hasMicAudio: Boolean
    ) {
        val sampleCount = byteCount / 2
        if (sampleCount <= 0) return
        ensureScratchCapacity(sampleCount)

        // Case 1: Only game audio active -> adaptive leveling + clean lookahead peak limiter
        if (hasGameAudio && !hasMicAudio) {
            var sumSq = 0.0
            var idx = 0
            for (s in 0 until sampleCount) {
                val filtered = gameHpf.process(readSample(gamePcm, idx))
                gameWork[s] = filtered
                sumSq += (filtered * filtered).toDouble()
                idx += 2
            }
            val gameRms = sqrt(sumSq / sampleCount).toFloat()
            updateGameLeveler(gameRms, targetRms = 5200f)

            val targetGain = gameAgcGain
            val gainStep = (targetGain - prevGameTotalGain) / sampleCount.toFloat()
            var gGain = prevGameTotalGain
            for (s in 0 until sampleCount) {
                mixWork[s] = gameWork[s] * gGain
                gGain += gainStep
            }
            prevGameTotalGain = targetGain
            applyLookaheadLimiterAndWrite(mixWork, gamePcm, sampleCount)
            return
        }

        // Case 2: Only mic audio active (mic PCM passed in gamePcm)
        if (!hasGameAudio && hasMicAudio) {
            val micSamples = (micBytesAvailable / 2).coerceAtMost(sampleCount)
            if (micSamples <= 0) return

            var sumSq = 0.0
            var idx = 0
            for (s in 0 until micSamples) {
                val hp = micHpf2.process(micHpf1.process(readSample(gamePcm, idx)))
                val clear = micPresence.process(hp)
                micWork[s] = clear
                sumSq += (hp * hp).toDouble()
                idx += 2
            }
            val micRms = sqrt(sumSq / micSamples).toFloat()
            updateMicEnvelopes(micRms)

            val targetGain = micAgcGain * micGateEnv
            val gainStep = (targetGain - prevMicTotalGain) / micSamples.toFloat()
            var mGain = prevMicTotalGain
            for (s in 0 until micSamples) {
                mixWork[s] = micWork[s] * mGain
                mGain += gainStep
            }
            prevMicTotalGain = targetGain
            applyLookaheadLimiterAndWrite(mixWork, gamePcm, micSamples)
            return
        }

        // Case 3: Both game audio AND mic audio active -> adaptive leveling + ducking + lookahead limiting
        val micSamples = (micBytesAvailable / 2).coerceAtMost(sampleCount)

        var gameSumSq = 0.0
        var micSumSq = 0.0
        var idx = 0
        for (s in 0 until sampleCount) {
            val gFiltered = gameHpf.process(readSample(gamePcm, idx))
            gameWork[s] = gFiltered
            gameSumSq += (gFiltered * gFiltered).toDouble()

            if (micPcm != null && s < micSamples) {
                val mHp = micHpf2.process(micHpf1.process(readSample(micPcm, idx)))
                micWork[s] = micPresence.process(mHp)
                micSumSq += (mHp * mHp).toDouble()
            }
            idx += 2
        }

        val gameRms = sqrt(gameSumSq / sampleCount).toFloat()
        val micRms = if (micPcm != null && micSamples > 0) {
            sqrt(micSumSq / micSamples).toFloat()
        } else {
            0f
        }

        updateGameLeveler(gameRms, targetRms = 4000f)
        updateMicEnvelopes(micRms)

        // Base game level adjusted smoothly; ducked down to ~42% during active speech
        val targetGameGain = gameAgcGain * (1.0f - 0.58f * duckEnv)
        val targetMicGain = micAgcGain * micGateEnv
        val gameStep = (targetGameGain - prevGameTotalGain) / sampleCount.toFloat()
        val micStep = (targetMicGain - prevMicTotalGain) / sampleCount.toFloat()

        var gGain = prevGameTotalGain
        var mGain = prevMicTotalGain
        for (s in 0 until sampleCount) {
            val g = gameWork[s] * gGain
            val m = if (micPcm != null && s < micSamples) {
                val out = micWork[s] * mGain
                lastMicOutSample = out
                out
            } else {
                // Smooth exponential tail to zero if mic buffer has a brief underrun
                lastMicOutSample *= 0.96f
                lastMicOutSample
            }
            mixWork[s] = g + m
            gGain += gameStep
            mGain += micStep
        }
        prevGameTotalGain = targetGameGain
        prevMicTotalGain = targetMicGain

        applyLookaheadLimiterAndWrite(mixWork, gamePcm, sampleCount)
    }

    private fun updateGameLeveler(gameRms: Float, targetRms: Float) {
        if (gameRms > 180f) {
            val desired = (targetRms / gameRms).coerceIn(0.55f, 1.35f)
            // Fast downward attenuation on loud bursts; gentle upward leveling on quiet games
            val coeff = if (desired < gameAgcGain) 0.18f else 0.03f
            gameAgcGain += (desired - gameAgcGain) * coeff
        } else {
            gameAgcGain += (0.85f - gameAgcGain) * 0.015f
        }
    }

    private fun updateMicEnvelopes(micRms: Float) {
        // Noise gate on HPF-filtered signal: soft 0.10 floor preserves natural room tone without dead-cuts
        val gateTarget = when {
            micRms >= 380f -> 1.0f
            micRms <= 140f -> 0.10f
            else -> 0.10f + 0.90f * ((micRms - 140f) / 240f)
        }
        val gateCoeff = if (gateTarget > micGateEnv) 0.42f else 0.07f
        micGateEnv += (gateTarget - micGateEnv) * gateCoeff

        // Speech ducking: fast attack, smooth ~450ms release
        val duckTarget = when {
            micRms >= 800f -> 1.0f
            micRms <= 300f -> 0.0f
            else -> (micRms - 300f) / 500f
        }
        val duckCoeff = if (duckTarget > duckEnv) 0.30f else 0.045f
        duckEnv += (duckTarget - duckEnv) * duckCoeff

        // Wide, smooth voice AGC targeting ~6200 RMS (-14.5 dBFS)
        if (micRms > 300f) {
            val desiredGain = (6200f / micRms).coerceIn(0.65f, 2.50f)
            val coeff = if (desiredGain < micAgcGain) 0.18f else 0.04f
            micAgcGain += (desiredGain - micAgcGain) * coeff
        } else {
            micAgcGain += (1.35f - micAgcGain) * 0.02f
        }
    }

    private fun applyLookaheadLimiterAndWrite(
        mix: FloatArray,
        outPcm: ByteArray,
        sampleCount: Int
    ) {
        val ceiling = 29160f // ~-1.0 dBFS true headroom so AAC never overshoots into 0 dBFS clip
        val lookahead = 32
        var idx = 0

        for (s in 0 until sampleCount) {
            val end = (s + lookahead).coerceAtMost(sampleCount)
            var windowPeak = 0f
            for (k in s until end) {
                val a = abs(mix[k])
                if (a > windowPeak) windowPeak = a
            }
            val neededGain = if (windowPeak > ceiling) {
                (ceiling / windowPeak).coerceAtLeast(0.12f)
            } else {
                1.0f
            }
            limiterGain = if (neededGain < limiterGain) {
                limiterGain + (neededGain - limiterGain) * 0.42f
            } else {
                limiterGain + (1.0f - limiterGain) * 0.0025f
            }
            val limited = mix[s] * limiterGain
            // Safety rail keeps peaks inside signed 16-bit even on an instantaneous 1-sample spike at chunk end
            val outSample = if (abs(limited) > ceiling) softLimit(limited) else limited.toInt()
            writeSample(outPcm, idx, outSample)
            idx += 2
        }
    }

    private fun ensureScratchCapacity(sampleCount: Int) {
        if (micWork.size < sampleCount) {
            micWork = FloatArray(sampleCount)
            gameWork = FloatArray(sampleCount)
            mixWork = FloatArray(sampleCount)
        }
    }

    private fun readSample(buf: ByteArray, offset: Int): Float {
        return ((buf[offset + 1].toInt() shl 8) or (buf[offset].toInt() and 0xFF)).toShort().toFloat()
    }

    private fun writeSample(buf: ByteArray, offset: Int, sample: Int) {
        buf[offset] = (sample and 0xFF).toByte()
        buf[offset + 1] = ((sample shr 8) and 0xFF).toByte()
    }

    companion object {
        /**
         * Computes how many fixed-size PCM chunks audio has fallen behind the wall-clock
         * video timeline beyond [toleranceUs], so dropped encoder buffers or silent
         * AudioPlaybackCapture stalls never pull audio ahead of video.
         */
        internal fun computeSyncPadChunks(
            wallElapsedUs: Long,
            encodedEndUs: Long,
            chunkDurationUs: Long,
            toleranceUs: Long = 60_000L,
            maxChunksPerStep: Int = 240
        ): Int {
            if (chunkDurationUs <= 0L) return 0
            val driftUs = wallElapsedUs - encodedEndUs
            if (driftUs <= toleranceUs) return 0
            return (driftUs / chunkDurationUs).toInt().coerceIn(0, maxChunksPerStep)
        }

        /**
         * Soft-knee limiter helper: linear up to 80% full-scale (~26,214),
         * then smoothly compresses peaks with tanh up to +-32,767 so audio never hard-wraps.
         */
        internal fun softLimit(sample: Float): Int {
            val maxVal = 32767f
            val threshold = 26214f // 0.80 * 32767
            val absVal = abs(sample)
            if (absVal <= threshold) {
                return sample.toInt()
            }
            val sign = if (sample >= 0f) 1f else -1f
            val excess = (absVal - threshold) / (maxVal - threshold)
            val compressed = threshold + (maxVal - threshold) * tanh(excess.toDouble()).toFloat()
            return (sign * compressed).toInt().coerceIn(-32767, 32767)
        }
    }
}
