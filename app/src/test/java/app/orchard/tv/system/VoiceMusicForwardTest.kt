package app.orchard.tv.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure parsing rules for forwarding music sentences to the qqsim package. */
class VoiceMusicForwardTest {
    @Test fun controlSentencesMapToOperateValues() {
        assertEquals("pause", VoiceRemote.musicControl("暂停"))
        assertEquals("pause", VoiceRemote.musicControl("停一下"))
        assertEquals("pause", VoiceRemote.musicControl("帮我暂停一下"))
        assertEquals("resume", VoiceRemote.musicControl("继续播放"))
        assertEquals("resume", VoiceRemote.musicControl("继续"))
        assertEquals("resume", VoiceRemote.musicControl("恢复播放"))
        assertEquals("next", VoiceRemote.musicControl("下一首"))
        assertEquals("next", VoiceRemote.musicControl("下一首歌曲"))
        assertEquals("next", VoiceRemote.musicControl("切歌"))
        assertEquals("prev", VoiceRemote.musicControl("上一首"))
        assertEquals("prev", VoiceRemote.musicControl("上一首歌曲"))
    }

    @Test fun controlWordsAreNotTurnedIntoSearches() {
        // "继续播放" contains "播放": if control were not checked first this would search for nothing.
        for (said in listOf("暂停", "停一下", "继续播放", "继续", "恢复播放", "下一首", "上一首")) {
            val ctrl = VoiceRemote.musicControl(said)
            val q = if (ctrl == null) VoiceRemote.musicSearchQuery(said) else null
            assertTrue("expected control for $said", ctrl != null && q == null)
        }
    }

    @Test fun searchSentencesStripWakeAndPlayPrefixes() {
        assertEquals("周杰伦", VoiceRemote.musicSearchQuery("小爱同学，帮我播放周杰伦"))
        assertEquals("周杰伦", VoiceRemote.musicSearchQuery("播放周杰伦"))
        assertEquals("晴天", VoiceRemote.musicSearchQuery("我想听晴天"))
        assertEquals("周杰伦 晴天", VoiceRemote.musicSearchQuery("来一首 周杰伦 晴天"))
        assertEquals("夜曲", VoiceRemote.musicSearchQuery("给我点歌：夜曲"))
        assertEquals("陈奕迅", VoiceRemote.musicSearchQuery("放一首陈奕迅"))
        assertEquals("陈奕迅", VoiceRemote.musicSearchQuery("听一下陈奕迅"))
        assertEquals("陈奕迅", VoiceRemote.musicSearchQuery("放歌 陈奕迅"))
    }

    @Test fun nonMusicAndBareRequestsReturnNull() {
        assertNull(VoiceRemote.musicSearchQuery("今天天气怎么样"))
        assertNull(VoiceRemote.musicSearchQuery("音量调大"))
        assertNull(VoiceRemote.musicSearchQuery("播放"))
        assertNull(VoiceRemote.musicSearchQuery("帮我播放"))
        assertNull(VoiceRemote.musicSearchQuery("小爱同学，我想听"))
    }

    @Test fun simulatorStaysOnNativeWhitelist() {
        // send() still leaves it to the assistant; only forwardMusicVoice drives it directly.
        assertTrue(VoiceRemote.isNative("com.tencent.qqmusictv"))
    }
}
