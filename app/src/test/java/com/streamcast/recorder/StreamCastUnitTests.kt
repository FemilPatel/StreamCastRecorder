package com.streamcast.recorder

import com.streamcast.recorder.gl.GlCompositor
import com.streamcast.recorder.model.NormalizedRect
import com.streamcast.recorder.model.StreamLayoutConfig
import com.streamcast.recorder.model.VideoOrientation
import com.streamcast.recorder.record.ScreenCastRecordService
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamCastUnitTests {

    @Test
    fun cameraRotation_standardSurfaceTexture_portraitAndLandscape() {
        // Sensor=270 (typical Android front camera), AOSP baseMatrix (no built-in rotation)
        assertEquals(270 to true, GlCompositor.computeCameraRotationAndSwap(false, 270, 0))
        assertEquals(0 to false, GlCompositor.computeCameraRotationAndSwap(false, 270, 90))
        assertEquals(90 to true, GlCompositor.computeCameraRotationAndSwap(false, 270, 180))
        assertEquals(180 to false, GlCompositor.computeCameraRotationAndSwap(false, 270, 270))
    }

    @Test
    fun cameraRotation_halPreRotatedSurfaceTexture_portraitAndLandscape() {
        // OEM HAL already rotated buffer to Portrait (0 deg), display rotates 0/90/180/270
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
    fun pcm16Mix_clampsWithoutOverflow() {
        // Sample 0: 25000 + 20000 -> clamped to 32767
        // Sample 1: -25000 + -20000 -> clamped to -32768
        val dst = byteArrayOf(
            (25000 and 0xFF).toByte(), ((25000 shr 8) and 0xFF).toByte(),
            (-25000 and 0xFF).toByte(), ((-25000 shr 8) and 0xFF).toByte()
        )
        val src = byteArrayOf(
            (20000 and 0xFF).toByte(), ((20000 shr 8) and 0xFF).toByte(),
            (-20000 and 0xFF).toByte(), ((-20000 shr 8) and 0xFF).toByte()
        )
        ScreenCastRecordService.mixPcm16InPlace(dst, src, 4)

        val out0 = ((dst[1].toInt() shl 8) or (dst[0].toInt() and 0xFF)).toShort().toInt()
        val out1 = ((dst[3].toInt() shl 8) or (dst[2].toInt() and 0xFF)).toShort().toInt()
        assertEquals(32767, out0)
        assertEquals(-32768, out1)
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
}
