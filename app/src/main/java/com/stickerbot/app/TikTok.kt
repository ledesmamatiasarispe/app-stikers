package com.stickerbot.app

import android.content.Context
import java.io.File

/** Descarga de videos de TikTok. */
object TikTok {
    fun download(ctx: Context, url: String, dest: File) {
        throw StickerException("Los links de TikTok todavía no funcionan en esta versión.")
    }
}
