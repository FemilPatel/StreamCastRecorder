package com.streamcast.recorder

import com.streamcast.recorder.gl.GlCompositor
import com.streamcast.recorder.model.FrameType
import com.streamcast.recorder.model.NormalizedRect
import com.streamcast.recorder.model.StreamLayoutConfig
import com.streamcast.recorder.model.VideoOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun layoutConfig_jsonRoundTrip_preservesAudioAndFrames() {
        val cfg = StreamLayoutConfig.defaultConfig(VideoOrientation.LANDSCAPE).apply {
            recordScreenAudio = true
            recordMic = false
            fps = 60
            resolutionShortSide = 1080
        }
        val restored = StreamLayoutConfig.fromJsonString(cfg.toJsonString())
        assertEquals(VideoOrientation.LANDSCAPE, restored.orientation)
        assertTrue(restored.recordScreenAudio)
        assertFalse(restored.recordMic)
        assertEquals(60, restored.fps)
        assertEquals(1920, restored.outputWidth())
        assertEquals(1080, restored.outputHeight())
        assertTrue(restored.frames.containsKey(FrameType.SCREEN))
        assertTrue(restored.frames.containsKey(FrameType.CAMERA))
        assertTrue(restored.frames.containsKey(FrameType.BANNER_1))
        assertTrue(restored.frames.containsKey(FrameType.BANNER_2))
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
