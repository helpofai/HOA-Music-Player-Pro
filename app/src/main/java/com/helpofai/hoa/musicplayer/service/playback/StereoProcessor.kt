/*
 * Copyright (c) 2026 HOA Music Player Pro contributors.
 *
 * Licensed under the GNU General Public License v3
 */
package com.helpofai.hoa.musicplayer.service.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp

/**
 * Professional Full-Stereo Phase-Preserving Processor (v10.1)
 *
 * Built on Media3 BaseAudioProcessor for robust lifecycle and zero playback stalling:
 * - Full-spectrum true-stereo Mid/Side Matrix (NO mono-bass summing — preserves complete L/R
 *   separation across all frequencies for stereo effects).
 * - Proper center attenuation when widening beyond 1.0x.
 * - Sample-rate-independent dynamic clarity expander (stereo-linked).
 * - Linear true-gain L/R balance pan.
 */
@UnstableApi
class StereoProcessor : BaseAudioProcessor() {
    @Volatile var balance: Float = 0f
    @Volatile var stereoWidth: Float = 1f
    @Volatile var clarity: Float = 0f

    // Dynamic Clarity (Upward Expander - Stereo Linked)
    private var peakEnv = 0f
    private var peakDecay = 0.9995f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.channelCount != 2 ||
            (inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT &&
             inputAudioFormat.encoding != C.ENCODING_PCM_16BIT)) {
            return AudioFormat.NOT_SET
        }

        val fs = inputAudioFormat.sampleRate.toFloat()
        // ~150ms release regardless of sample rate (44.1 / 48 / 96 / 192 kHz)
        peakDecay = exp(-1f / (0.150f * fs)).coerceIn(0.9f, 0.99999f)

        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val outBuffer = replaceOutputBuffer(remaining)

        val curBalance = balance
        val curWidth = stereoWidth
        val curClarity = clarity

        // Fast bit-perfect bypass when at neutral settings
        if (curBalance == 0f && curWidth == 1f && curClarity <= 0f) {
            outBuffer.put(inputBuffer)
            outBuffer.flip()
            return
        }

        val is16Bit = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT
        val bytesPerSample = if (is16Bit) 2 else 4

        // Full-spectrum Mid/Side width scaling (no mono bass summing)
        val width = curWidth.coerceIn(0f, 2f)
        val sideGain = width
        val midGain = if (width > 1f) (1f - (width - 1f) * 0.15f).coerceIn(0.7f, 1f) else 1f

        // Linear True-Gain Pan Law (-1 = Full Left, 0 = Center, +1 = Full Right)
        val bal = curBalance.coerceIn(-1f, 1f)
        val bL = if (bal > 0f) 1f - bal else 1f
        val bR = if (bal < 0f) 1f + bal else 1f

        val position = inputBuffer.position()
        val limit = inputBuffer.limit()
        var i = position
        while (i < limit) {
            var procL: Float
            var procR: Float
            if (is16Bit) {
                procL = inputBuffer.getShort(i).toFloat() / 32768f
                procR = inputBuffer.getShort(i + bytesPerSample).toFloat() / 32768f
            } else {
                procL = inputBuffer.getFloat(i)
                procR = inputBuffer.getFloat(i + bytesPerSample)
            }

            // ── 1. Dynamic Upward Clarity (Stereo-Linked) ────────────
            if (curClarity > 0f) {
                val maxAbs = maxOf(abs(procL), abs(procR))
                peakEnv = if (maxAbs > peakEnv) maxAbs else peakEnv * peakDecay
                val boost = (peakEnv * curClarity * 0.35f).coerceAtMost(0.4f)
                procL *= (1f + boost)
                procR *= (1f + boost)
            }

            // ── 2. Full-Spectrum True-Stereo Mid/Side Matrix ─────────
            val mid = (procL + procR) * 0.5f
            val side = (procL - procR) * 0.5f

            val procMid = mid * midGain
            val procSide = side * sideGain

            var outL = procMid + procSide
            var outR = procMid - procSide

            // ── 3. L/R Balance Pan ───────────────────────────────────
            if (bal != 0f) {
                outL *= bL
                outR *= bR
            }

            outL = outL.coerceIn(-1f, 1f)
            outR = outR.coerceIn(-1f, 1f)

            if (is16Bit) {
                outBuffer.putShort((outL * 32767f).toInt().coerceIn(-32768, 32767).toShort())
                outBuffer.putShort((outR * 32767f).toInt().coerceIn(-32768, 32767).toShort())
            } else {
                outBuffer.putFloat(outL)
                outBuffer.putFloat(outR)
            }
            i += bytesPerSample * 2
        }

        inputBuffer.position(limit)
        outBuffer.flip()
    }

    override fun onFlush() {
        peakEnv = 0f
    }

    override fun onReset() {
        onFlush()
    }
}
