package com.stickerbot.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class TikTokTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun descargaVideoPublico() {
        val f = File(ctx.cacheDir, "tt.mp4")
        TikTok.download(ctx, "https://www.tiktok.com/@tiktok/video/7710348513128828191", f)
        Log.i("TikTokTest", "bajó ${f.length()} bytes, video ${StickerMaker.videoDurationMs(f)} ms, sonido ${Audio.durationMs(f)} ms")
        assertTrue(f.length() > 100_000)
        assertTrue(Audio.hasAudio(f))
        val st = StickerMaker.make(f, null, ctx.cacheDir, 10_000, 3_000)
        assertTrue(st.webp.length() in 1..StickerMaker.MAX_BYTES)
    }
}
