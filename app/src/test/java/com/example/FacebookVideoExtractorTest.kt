package com.example

import com.example.scraper.FacebookVideoExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FacebookVideoExtractorTest {

    @Test
    fun normalizeFacebookUrl_handlesShortAndMobileLinks() {
        assertEquals(
            "https://www.facebook.com/nasa",
            FacebookVideoExtractor.normalizeFacebookUrl("m.facebook.com/nasa")
        )
        assertEquals(
            "https://www.facebook.com/nasa/videos",
            FacebookVideoExtractor.toVideosTabUrl("https://www.facebook.com/nasa")
        )
        assertEquals(
            "https://www.facebook.com/profile.php?id=12345&sk=videos",
            FacebookVideoExtractor.toVideosTabUrl("https://www.facebook.com/profile.php?id=12345")
        )
        assertNull(FacebookVideoExtractor.normalizeFacebookUrl("https://youtube.com/watch?v=123"))
    }

    @Test
    fun extractEmbeddedVideoObjects_preservesNewestFirstOrderAndPairsHdSd() {
        val sampleHtml = """
            <html><head><title>Tech Page | Facebook</title></head><body>
            <script>
            {"video_id":"11111111","browser_native_hd_url":"https:\/\/video.xx.fbcdn.net\/hd1.mp4","browser_native_sd_url":"https:\/\/video.xx.fbcdn.net\/sd1.mp4","name":"Newest Clip"}
            {"video_id":"22222222","playable_url_quality_hd":"https:\/\/video.xx.fbcdn.net\/hd2.mp4","playable_url":"https:\/\/video.xx.fbcdn.net\/sd2.mp4","name":"Older Clip"}
            </script>
            </body></html>
        """.trimIndent()

        val extractor = FacebookVideoExtractor()
        val items = extractor.extractEmbeddedVideoObjects(sampleHtml, "https://www.facebook.com/tech/videos")

        assertEquals(2, items.size)
        assertEquals("11111111", items[0].id)
        assertEquals("https://video.xx.fbcdn.net/hd1.mp4", items[0].hdStreamUrl)
        assertEquals("https://video.xx.fbcdn.net/sd1.mp4", items[0].sdStreamUrl)
        assertEquals("22222222", items[1].id)
        assertNotNull(items[1].hdStreamUrl)
    }

    @Test
    fun extractVideoPostUrls_findsReelsAndVideos() {
        val html = """
            <a href="/nasa/videos/987654321/">Video</a>
            <a href="https://www.facebook.com/reel/555666777/">Reel</a>
        """.trimIndent()

        val extractor = FacebookVideoExtractor()
        val urls = extractor.extractVideoPostUrls(html)

        assertTrue(urls.any { it.contains("987654321") })
        assertTrue(urls.any { it.contains("555666777") })
    }
}
