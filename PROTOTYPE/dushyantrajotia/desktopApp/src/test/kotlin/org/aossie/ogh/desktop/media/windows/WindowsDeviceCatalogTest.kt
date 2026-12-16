package org.aossie.ogh.desktop.media.windows

import com.ogh.shared.domain.VideoSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsDeviceCatalogTest {

    @Test
    fun parseDshowDeviceList_handlesModernTaggedOutputAndIgnoresAltNames() {
        val sample = """
            [dshow @ 000001] "Integrated Webcam" (video)
            [dshow @ 000001]   Alternative name "@device_pnp_\\?\usb#vid_04f2"
            [dshow @ 000001] "USB Capture Cam" (video)
            [dshow @ 000001] "Microphone Array (Realtek)" (audio)
            [dshow @ 000001]   Alternative name "@device_cm_{33d9a762}"
            [dshow @ 000001] "Stereo Mix (Realtek)" (audio)
        """.trimIndent()

        val (videos, audios) = WindowsDeviceCatalog.parseDshowDeviceList(sample)
        assertEquals(listOf("Integrated Webcam", "USB Capture Cam"), videos)
        assertEquals(listOf("Microphone Array (Realtek)", "Stereo Mix (Realtek)"), audios)
    }

    @Test
    fun parseDshowDeviceList_handlesLegacySectionHeaders() {
        val sample = """
            [dshow @ 000001] DirectShow video devices (some may be both video and audio devices)
            [dshow @ 000001]  "OBS Virtual Camera"
            [dshow @ 000001] DirectShow audio devices
            [dshow @ 000001]  "Headset Mic"
        """.trimIndent()

        val (videos, audios) = WindowsDeviceCatalog.parseDshowDeviceList(sample)
        assertEquals(listOf("OBS Virtual Camera"), videos)
        assertEquals(listOf("Headset Mic"), audios)
    }

    @Test
    fun loopbackDetectionAndCameraMapping_reflectEnumeratedHardware() {
        assertTrue(WindowsDeviceCatalog.isLoopbackDeviceName("Stereo Mix (Realtek Audio)"))
        assertTrue(WindowsDeviceCatalog.isLoopbackDeviceName("CABLE Output (VB-Audio Virtual Cable)"))
        assertFalse(WindowsDeviceCatalog.isLoopbackDeviceName("Microphone (Blue Yeti)"))

        val oneCam = WindowsMediaDevices(listOf("Integrated Cam"), listOf("Mic"), emptyList())
        assertEquals(listOf(VideoSource.SCREEN, VideoSource.BACK_CAMERA), oneCam.videoSources())
        assertEquals("Integrated Cam", oneCam.cameraDeviceFor(VideoSource.BACK_CAMERA))

        val twoCams = WindowsMediaDevices(listOf("Rear Cam", "Front Cam"), listOf("Mic"), emptyList())
        assertEquals(
            listOf(VideoSource.SCREEN, VideoSource.BACK_CAMERA, VideoSource.FRONT_CAMERA),
            twoCams.videoSources(),
        )
        assertEquals("Front Cam", twoCams.cameraDeviceFor(VideoSource.FRONT_CAMERA))

        val zeroCams = WindowsMediaDevices(emptyList(), emptyList(), emptyList())
        assertNull(zeroCams.cameraDeviceFor(VideoSource.BACK_CAMERA))
        assertEquals(listOf(VideoSource.SCREEN), zeroCams.videoSources())
    }
}

