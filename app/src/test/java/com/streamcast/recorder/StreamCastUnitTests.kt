package com.streamcast.recorder

import com.streamcast.recorder.StreamCastApp
import com.streamcast.recorder.audio.AudioMixerProcessor
import com.streamcast.recorder.audio.PcmRingBuffer
import com.streamcast.recorder.gl.GlCompositor
import com.streamcast.recorder.model.FrameType
import com.streamcast.recorder.model.NormalizedRect
import com.streamcast.recorder.model.StreamLayoutConfig
import com.streamcast.recorder.model.VideoOrientation
import com.streamcast.recorder.record.RecorderStateHolder
import com.streamcast.recorder.record.RecorderStatus
import com.streamcast.recorder.record.RecordingState
import com.streamcast.recorder.util.BannerBitmapRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class StreamCastUnitTests {

    @Test
    fun cameraRotation_standardSurfaceTexture_portraitAndLandscape() {
        assertEquals(270 to true, GlCompositor.computeCameraRotationAndSwap(false, 270, 0))
        assertEquals(0 to false, GlCompositor.computeCameraRotationAndSwap(false, 270, 90))
        assertEquals(90 to true, GlCompositor.computeCameraRotationAndSwap(false, 270, 180))
        assertEquals(180 to false, GlCompositor.computeCameraRotationAndSwap(false, 270, 270))
    }

    @Test
    fun cameraRotation_halPreRotatedSurfaceTexture_portraitAndLandscape() {
        assertEquals(0 to true, GlCompositor.computeCameraRotationAndSwap(true, 270, 0))
        assertEquals(270 to false, GlCompositor.computeCameraRotationAndSwap(true, 270, 90))
        assertEquals(180 to true, GlCompositor.computeCameraRotationAndSwap(true, 270, 180))
        assertEquals(90 to false, GlCompositor.computeCameraRotationAndSwap(true, 270, 270))
    }

    @Test
    fun layoutConfig_outputDimensions_respectOrientationAndResolution() {
        val land720 = StreamLayoutConfig(orientation = VideoOrientation.LANDSCAPE, resolutionShortSide = 720, canvasBgColor = 0)
        assertEquals(1280, land720.outputWidth())
        assertEquals(720, land720.outputHeight())

        val land1080 = StreamLayoutConfig(orientation = VideoOrientation.LANDSCAPE, resolutionShortSide = 1080, canvasBgColor = 0)
        assertEquals(1920, land1080.outputWidth())
        assertEquals(1080, land1080.outputHeight())

        val port720 = StreamLayoutConfig(orientation = VideoOrientation.PORTRAIT, resolutionShortSide = 720, canvasBgColor = 0)
        assertEquals(720, port720.outputWidth())
        assertEquals(1280, port720.outputHeight())

        val port1080 = StreamLayoutConfig(orientation = VideoOrientation.PORTRAIT, resolutionShortSide = 1080, canvasBgColor = 0)
        assertEquals(1080, port1080.outputWidth())
        assertEquals(1920, port1080.outputHeight())
    }

    @Test
    fun pcmRingBuffer_streamsContinuouslyAcrossWrapAround() {
        val ring = PcmRingBuffer(capacityBytes = 8192)
        val chunk = ByteArray(2048)

        // Write 3 chunks (6144 bytes > 4096 prime threshold) with sequential sample IDs
        for (c in 0 until 3) {
            for (i in 0 until 1024) {
                val sample = (c * 1024 + i).toShort().toInt()
                chunk[i * 2] = (sample and 0xFF).toByte()
                chunk[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
            }
            ring.write(chunk, chunk.size)
        }

        // Read 3 chunks back and verify zero dropped or out-of-order samples
        val out = ByteArray(2048)
        for (c in 0 until 3) {
            val read = ring.read(out, out.size)
            assertEquals(2048, read)
            for (i in 0 until 1024) {
                val expected = (c * 1024 + i).toShort()
                val actual = ((out[i * 2 + 1].toInt() shl 8) or (out[i * 2].toInt() and 0xFF)).toShort()
                assertEquals(expected, actual)
            }
        }
    }

    @Test
    fun softLimiter_compressesLoudPeaksWithoutHardWrap() {
        val normal = AudioMixerProcessor.softLimit(12000f)
        assertEquals(12000, normal)

        val peakPos = AudioMixerProcessor.softLimit(45000f)
        assertTrue(peakPos in 26215..32767)

        val peakNeg = AudioMixerProcessor.softLimit(-45000f)
        assertTrue(peakNeg in -32767..-26215)
    }

    @Test
    fun audioMixer_ducksGameAudioSmoothlyWhenVoiceActive() {
        val mixer = AudioMixerProcessor(48000)
        val bytes = 2048
        val loudGame = ByteArray(bytes)
        val voice = ByteArray(bytes)

        // Fill game with constant 10000 amplitude and voice with alternating 4000 amplitude (~400Hz tone)
        for (i in 0 until bytes / 2) {
            val g = 10000
            loudGame[i * 2] = (g and 0xFF).toByte()
            loudGame[i * 2 + 1] = ((g shr 8) and 0xFF).toByte()

            val v = if ((i / 60) % 2 == 0) 4000 else -4000
            voice[i * 2] = (v and 0xFF).toByte()
            voice[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }

        // Run several frames so ducking envelope settles smoothly without clipping
        repeat(12) {
            val gameCopy = loudGame.copyOf()
            mixer.processAndMix(
                gamePcm = gameCopy,
                micPcm = voice,
                byteCount = bytes,
                micBytesAvailable = bytes,
                hasGameAudio = true,
                hasMicAudio = true
            )
            for (i in 0 until bytes / 2) {
                val sample = ((gameCopy[i * 2 + 1].toInt() shl 8) or (gameCopy[i * 2].toInt() and 0xFF)).toShort().toInt()
                assertTrue("Sample should stay well below hard clip", abs(sample) < 32767)
            }
        }
    }

    @Test
    fun bannerMetrics_aspectRatioAndMimeValidation_formatAccurately() {
        assertEquals("16 : 9 (Horizontal)", BannerBitmapRenderer.formatAspectRatio(1920, 1080))
        assertEquals("1 : 1 (Square)", BannerBitmapRenderer.formatAspectRatio(500, 500))
        assertEquals("1 : 3.14 (Vertical)", BannerBitmapRenderer.formatAspectRatio(179, 562))
        assertEquals("7.65 : 1 (Horizontal)", BannerBitmapRenderer.formatAspectRatio(1101, 144))

        assertTrue(BannerBitmapRenderer.isSupportedMime("image/png"))
        assertTrue(BannerBitmapRenderer.isSupportedMime("image/jpeg"))
        assertTrue(BannerBitmapRenderer.isSupportedMime("image/webp"))
        assertFalse(BannerBitmapRenderer.isSupportedMime("image/gif"))
        assertFalse(BannerBitmapRenderer.isSupportedMime("video/mp4"))
        assertEquals("2.50 MB", BannerBitmapRenderer.formatFileSize(2621440L))
    }

    @Test
    fun bannerFitBounds_preservesAspectRatioWithoutCropping() {
        // Wide banner image (2000x200, 10:1) inside 1101x144 (7.65:1) box
        val wideFit = BannerBitmapRenderer.computeFitBounds(
            srcWidth = 2000,
            srcHeight = 200,
            dstLeft = 0f,
            dstTop = 0f,
            dstRight = 1101f,
            dstBottom = 144f
        )
        assertEquals(1101f, wideFit.width, 0.01f)
        assertEquals(110.1f, wideFit.height, 0.05f)
        assertEquals(10.0f, wideFit.width / wideFit.height, 0.01f)
        assertTrue(wideFit.left >= 0f && wideFit.top >= 0f && wideFit.right <= 1101f && wideFit.bottom <= 144f)

        // Tall banner image (200x1000, 1:5) inside 179x562 box
        val tallFit = BannerBitmapRenderer.computeFitBounds(
            srcWidth = 200,
            srcHeight = 1000,
            dstLeft = 4f,
            dstTop = 4f,
            dstRight = 175f,
            dstBottom = 558f
        )
        assertEquals(554f, tallFit.height, 0.05f)
        assertEquals(110.8f, tallFit.width, 0.05f)
        assertEquals(0.2f, tallFit.width / tallFit.height, 0.005f)
        assertTrue(tallFit.left >= 4f && tallFit.top >= 4f && tallFit.right <= 175f && tallFit.bottom <= 558f)
    }

    @Test
    fun normalizedRect_clamp_enforcesBoundsAndMinSize() {
        val rect = NormalizedRect(x = 0.95f, y = -0.2f, width = 0.02f, height = 1.5f)
        rect.clamp(minSize = 0.08f)
        assertEquals(0.08f, rect.width, 0.0001f)
        assertEquals(1.0f, rect.height, 0.0001f)
        assertEquals(0.92f, rect.x, 0.0001f)
        assertEquals(0.0f, rect.y, 0.0001f)
    }

    @Test
    fun pcmRingBuffer_rePrimesCleanlyAfterUnderrun() {
        val ring = PcmRingBuffer(capacityBytes = 16384)
        val chunk = ByteArray(2048) { 0x12 }

        // Prime and drain completely
        ring.write(chunk, chunk.size)
        ring.write(chunk, chunk.size)
        val out = ByteArray(2048)
        assertEquals(2048, ring.read(out, out.size))
        assertEquals(2048, ring.read(out, out.size))

        // After underrun, 1 chunk (2048 < 4096) must wait to re-prime before reading
        ring.write(chunk, chunk.size)
        assertEquals(0, ring.read(out, out.size))
        ring.write(chunk, chunk.size)
        assertEquals(2048, ring.read(out, out.size))
    }

    @Test
    fun audioMixer_lookaheadLimiter_preventsHardClippingOnLoudGameAudio() {
        val mixer = AudioMixerProcessor(48000)
        val bytes = 2048
        val loudSine = ByteArray(bytes)
        for (i in 0 until bytes / 2) {
            val s = (31500.0 * sin(2.0 * PI * 440.0 * i / 48000.0)).toInt()
            loudSine[i * 2] = (s and 0xFF).toByte()
            loudSine[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }

        var maxObserved = 0
        repeat(15) {
            val buf = loudSine.copyOf()
            mixer.processAndMix(
                gamePcm = buf,
                micPcm = null,
                byteCount = bytes,
                micBytesAvailable = 0,
                hasGameAudio = true,
                hasMicAudio = false
            )
            for (i in 0 until bytes / 2) {
                val sample = abs(((buf[i * 2 + 1].toInt() shl 8) or (buf[i * 2].toInt() and 0xFF)).toShort().toInt())
                if (sample > maxObserved) maxObserved = sample
            }
        }
        assertTrue("Peak ($maxObserved) must stay safely below 0 dBFS clip", maxObserved <= 30500)
    }

    @Test
    fun audioMixer_highPassFilter_suppressesLowRumbleBelow95Hz() {
        val mixer = AudioMixerProcessor(48000)
        val bytes = 2048
        val rumble = ByteArray(bytes)
        var phase = 0.0
        val step = 2.0 * PI * 30.0 / 48000.0

        var lastRms = 0.0
        repeat(20) {
            for (i in 0 until bytes / 2) {
                val s = (8000.0 * sin(phase)).toInt()
                phase += step
                rumble[i * 2] = (s and 0xFF).toByte()
                rumble[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
            mixer.processAndMix(
                gamePcm = rumble,
                micPcm = null,
                byteCount = bytes,
                micBytesAvailable = bytes,
                hasGameAudio = false,
                hasMicAudio = true
            )
            var sumSq = 0.0
            for (i in 0 until bytes / 2) {
                val v = ((rumble[i * 2 + 1].toInt() shl 8) or (rumble[i * 2].toInt() and 0xFF)).toShort().toDouble()
                sumSq += v * v
            }
            lastRms = sqrt(sumSq / (bytes / 2))
        }
        assertTrue("30 Hz rumble RMS ($lastRms) should be heavily attenuated", lastRms < 600.0)
    }

    @Test
    fun audioMixer_voiceBand300Hz_remainsStrongAndAudible() {
        val mixer = AudioMixerProcessor(48000)
        val bytes = 2048
        val speech = ByteArray(bytes)
        var phase = 0.0
        val step = 2.0 * PI * 300.0 / 48000.0

        var lastRms = 0.0
        repeat(15) {
            for (i in 0 until bytes / 2) {
                val s = (2500.0 * sin(phase)).toInt()
                phase += step
                speech[i * 2] = (s and 0xFF).toByte()
                speech[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
            mixer.processAndMix(
                gamePcm = speech,
                micPcm = null,
                byteCount = bytes,
                micBytesAvailable = bytes,
                hasGameAudio = false,
                hasMicAudio = true
            )
            var sumSq = 0.0
            for (i in 0 until bytes / 2) {
                val v = ((speech[i * 2 + 1].toInt() shl 8) or (speech[i * 2].toInt() and 0xFF)).toShort().toDouble()
                sumSq += v * v
            }
            lastRms = sqrt(sumSq / (bytes / 2))
        }
        assertTrue("Voice band 300 Hz RMS ($lastRms) should be lifted cleanly into broadcast range", lastRms in 2000.0..12000.0)
    }

    @Test
    fun cleanStaleShaderCacheFiles_deletesOnlyShaderBinariesAndKeepsOtherFiles() {
        val tempDir = Files.createTempDirectory("streamcast_code_cache").toFile()
        try {
            val shader1 = File(tempDir, "com.android.opengl.shaders_cache").apply { writeText("bin1") }
            val shader2 = File(tempDir, "vk_shader_cache.bin").apply { writeText("bin2") }
            val unrelated = File(tempDir, "user_banner.png").apply { writeText("keep") }

            val removed = StreamCastApp.cleanStaleShaderCacheFiles(tempDir)
            assertEquals(2, removed)
            assertFalse(shader1.exists())
            assertFalse(shader2.exists())
            assertTrue(unrelated.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun recorderStateHolder_resetOnColdStartRestoresIdleState() {
        RecorderStateHolder.update {
            it.copy(state = RecordingState.RECORDING, elapsedSeconds = 42L, errorMessage = "stale")
        }
        RecorderStateHolder.update { RecorderStatus() }
        assertEquals(RecordingState.IDLE, RecorderStateHolder.status.value.state)
        assertEquals(0L, RecorderStateHolder.status.value.elapsedSeconds)
        assertEquals(null, RecorderStateHolder.status.value.errorMessage)
    }

    @Test
    fun audioSync_computeSyncPadChunks_ignoresNormalJitterAndCatchesLargeDrift() {
        val chunkDurUs = 21_333L

        // Within 60ms tolerance -> no padding injected
        assertEquals(
            0,
            AudioMixerProcessor.computeSyncPadChunks(
                wallElapsedUs = 1_040_000L,
                encodedEndUs = 1_000_000L,
                chunkDurationUs = chunkDurUs
            )
        )

        // 4.0s AudioPlaybackCapture silence stall -> ~187 pad chunks to lock back onto video clock
        val pad = AudioMixerProcessor.computeSyncPadChunks(
            wallElapsedUs = 5_000_000L,
            encodedEndUs = 1_000_000L,
            chunkDurationUs = chunkDurUs
        )
        assertEquals(187, pad)

        // Respects maxChunksPerStep cap
        assertEquals(
            24,
            AudioMixerProcessor.computeSyncPadChunks(
                wallElapsedUs = 10_000_000L,
                encodedEndUs = 0L,
                chunkDurationUs = chunkDurUs,
                maxChunksPerStep = 24
            )
        )
    }
}
