package app.orchard.tv.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The assistant names the foreground app on every instruction, and we hand the sentence back to
 * it when that app is one it controls natively. Both halves of that decision are pure: parsing the
 * `top{}` field and deciding whether a package is in the native set.
 */
class VoiceWhitelistTest {
    private fun topPackage(line: String): String? =
        VoiceRemote.TOP.find(line)?.groupValues?.get(1)

    @Test fun parsesTheSpacedFormTheAssistantLogs() {
        // The exact shape captured on the Redmi A Pro 75: a space around the pipe.
        val line = "12-08 21:30:23.321 D/=vc=app=proc=: OpIoPool-thread-5 | " +
            "handleOperate|top{com.github.tvbox.osc.jun | " +
            "com.github.tvbox.osc.ui.activity.DetailActivity}"
        assertEquals("com.github.tvbox.osc.jun", topPackage(line))
    }

    @Test fun parsesTheCompactFormToo() {
        // The same line also appears with no spaces around the pipe in the capture.
        val line = "handleOperate|top{com.github.tvbox.osc.jun|com.github.tvbox.osc.ui.activity.DetailActivity}"
        assertEquals("com.github.tvbox.osc.jun", topPackage(line))
    }

    @Test fun ignoresLinesWithoutTheTopField() {
        assertNullSafe(topPackage("handleOperate, opt: PAUSE_PLAYING, detail: "))
        assertNullSafe(topPackage("receive nlp instruction PlaybackController.Pause"))
        assertNullSafe(topPackage("showToastCard: 请问你想播放什么？"))
    }

    @Test fun nativeAppsAreHandedOff() {
        // Installed on this TV, and every package the assistant ships an app processor for.
        listOf(
            "com.tencent.qqmusictv",
            "com.mitv.mivideoplayer",
            "com.xiaomi.mitv.mediaexplorer",
            "com.mgtv.tv.vod",
            "com.gala.video",
            "com.ktcp.video",
            "com.dangbei.dbmusic",
            "com.kugou.android.tv",
            "com.mitv.tvhome",
        ).forEach { assertTrue(it, VoiceRemote.isNative(it)) }
    }

    @Test fun theFallbackPlayerIsNotNative() {
        // TVBox is the reason this fallback exists; it must never be handed back to the assistant.
        assertFalse(VoiceRemote.isNative("com.github.tvbox.osc.jun"))
        assertFalse(VoiceRemote.isNative("com.ts.launcher"))
        assertFalse(VoiceRemote.isNative("com.vinylla.tv"))
    }

    private fun assertNullSafe(value: String?) {
        assertTrue("expected null but was $value", value == null)
    }
}
