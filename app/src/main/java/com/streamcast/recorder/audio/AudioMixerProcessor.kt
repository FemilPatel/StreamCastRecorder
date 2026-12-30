package com.streamcast.recorder.audio

import kotlin.math.abs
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
    private val primeThresholdBytes = 4096 // ~42ms jitter cushion at 48kHz mono 16-bit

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
     * Returns actual byte count copied (0 if waiting for initial jitter prime).
     */
    @Synchronized
    fun read(dst: ByteArray, length: Int): Int {
        if (!primed || available < 2) return 0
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
 * Real-time studio-style PCM16 mixer:
 * - 85Hz high-pass filter on mic to remove handling rumble & DC offset
 * - Smooth noise gate on mic to remove static hiss during silence
 * - Smooth auto-ducking on game audio when speaking so both remain clear & balanced
 * - Soft-knee tanh limiter to eliminate hard clipping & crackling
 */
class AudioMixerProcessor(sampleRate: Int = 48000) {

    // 1st-order high-pass filter state for mic (~85Hz cutoff)
    private val hpAlpha: Float = run {
        val rc = 1.0f / (2.0f * Math.PI.toFloat() * 85.0f)
        val dt = 1.0f / sampleRate.toFloat()
        rc / (rc + dt)
    }
    private var prevMicRaw = 0f
    private var prevMicHp = 0f

    // Smooth envelopes (0f..1f)
    private var micGateEnv = 0f
    private var duckEnv = 0f
    private var micAgcGain = 1.45f
    private var lastMicOutSample = 0f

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

        // Case 1: Only game audio active -> normalize cleanly with soft limiter (no clipping)
        if (hasGameAudio && !hasMicAudio) {
            var i = 0
            while (i + 1 < byteCount) {
                val g = readSample(gamePcm, i) * 0.90f
                writeSample(gamePcm, i, softLimit(g))
                i += 2
            }
            return
        }

        // Case 2: Only mic audio active -> high-pass + noise gate + smooth AGC + soft limiter
        if (!hasGameAudio && hasMicAudio) {
            val micSamples = micBytesAvailable / 2
            if (micSamples <= 0) return
            val rms = computeRms(gamePcm, micSamples)
            updateMicEnvelopes(rms)

            var i = 0
            while (i + 1 < micSamples * 2) {
                val raw = readSample(gamePcm, i)
                val clean = filterMicSample(raw) * micAgcGain * micGateEnv
                writeSample(gamePcm, i, softLimit(clean))
                i += 2
            }
            return
        }

        // Case 3: Both game audio AND mic audio active -> balanced mix + smooth ducking
        val micSamples = (micBytesAvailable / 2).coerceAtMost(sampleCount)
        val micRms = if (micPcm != null && micSamples > 0) {
            computeRms(micPcm, micSamples)
        } else {
            0f
        }
        updateMicEnvelopes(micRms)

        // Smoothly duck game audio from 0.72 -> 0.40 when user speaks
        val gameGain = 0.72f - (0.32f * duckEnv)

        var idx = 0
        for (s in 0 until sampleCount) {
            val g = readSample(gamePcm, idx) * gameGain

            val m = if (micPcm != null && s < micSamples) {
                val filtered = filterMicSample(readSample(micPcm, idx))
                val out = filtered * micAgcGain * micGateEnv
                lastMicOutSample = out
                out
            } else {
                // Smoothly decay last mic sample toward 0 if mic buffer briefly runs dry (no click)
                lastMicOutSample *= 0.92f
                lastMicOutSample
            }

            writeSample(gamePcm, idx, softLimit(g + m))
            idx += 2
        }
    }

    private fun filterMicSample(raw: Float): Float {
        val hp = hpAlpha * (prevMicHp + raw - prevMicRaw)
        prevMicRaw = raw
        prevMicHp = hp
        return hp
    }

    private fun updateMicEnvelopes(micRms: Float) {
        // Noise gate: open smoothly above ~260 RMS (~-42 dBFS), close gently to 0.12 (never dead-cut)
        val gateTarget = when {
            micRms >= 420f -> 1.0f
            micRms <= 160f -> 0.12f
            else -> 0.12f + 0.88f * ((micRms - 160f) / 260f)
        }
        val gateCoeff = if (gateTarget > micGateEnv) 0.35f else 0.06f
        micGateEnv += (gateTarget - micGateEnv) * gateCoeff

        // Speech ducking: fast attack (~25ms), gentle release (~450ms)
        val duckTarget = when {
            micRms >= 900f -> 1.0f
            micRms <= 350f -> 0.0f
            else -> (micRms - 350f) / 550f
        }
        val duckCoeff = if (duckTarget > duckEnv) 0.28f else 0.045f
        duckEnv += (duckTarget - duckEnv) * duckCoeff

        // Gentle AGC: keep voice clearly audible (target ~5500 RMS) without amplifying room noise
        if (micRms > 450f) {
            val desiredGain = (5800f / micRms).coerceIn(0.85f, 1.85f)
            micAgcGain += (desiredGain - micAgcGain) * 0.05f
        } else {
            // Drift back toward neutral 1.35x during silence
            micAgcGain += (1.35f - micAgcGain) * 0.02f
        }
    }

    private fun computeRms(pcm: ByteArray, sampleCount: Int): Float {
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var idx = 0
        for (s in 0 until sampleCount) {
            val v = readSample(pcm, idx)
            sumSq += (v * v).toDouble()
            idx += 2
        }
        return sqrt(sumSq / sampleCount).toFloat()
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
         * Soft-knee limiter: linear up to 80% full-scale (~26,214),
         * then smoothly compresses peaks with tanh up to +-32,767 so audio never clips/crackles.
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
