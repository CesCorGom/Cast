package cr.casttodo.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    private fun probe(format: String, v: String, pix: String, a: String, ch: Int = 2) =
        Probe(format, 60.0, VideoStream(v, pix, "", 1920, 1080), listOf(AudioStream(1, a, ch, "")))

    @Test fun mp4CompatibleVaDirecto() {
        assertEquals(Plan.Direct("video/mp4"),
            Planner.plan(probe("mov,mp4,m4a,3gp,3g2,mj2", "h264", "yuv420p", "aac"), "mp4", TvSupport()))
    }

    @Test fun mkvConDtsSoloConvierteAudio() {
        val p = Planner.plan(probe("matroska,webm", "h264", "yuv420p", "dts", 6), "mkv", TvSupport()) as Plan.Convert
        assertTrue(p.copyVideo && !p.copyAudio)
    }

    @Test fun hevcDependeDeLaTv() {
        val p = probe("matroska,webm", "hevc", "yuv420p10le", "eac3", 6)
        assertTrue(!(Planner.plan(p, "mkv", TvSupport()) as Plan.Convert).copyVideo)
        assertTrue((Planner.plan(p, "mkv", TvSupport(hevc = true)) as Plan.Convert).fmp4)
    }

    @Test fun subtitulosConDesfase() {
        val vtt = Subtitles.toVtt("1\n00:01:10,000 --> 00:01:12,000\nHola\n", 60.0)
        assertTrue("00:00:10.000 --> 00:00:12.000\nHola" in vtt)
    }
}
