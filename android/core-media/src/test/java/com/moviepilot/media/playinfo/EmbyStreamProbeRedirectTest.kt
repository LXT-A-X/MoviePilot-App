package com.moviepilot.media.playinfo

import com.moviepilot.media.MediaPlaybackRequest
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 探测重定向的凭据边界回归：
 * `HttpURLConnection` 必须关闭自动跳转，每个 `Location` 都重新按目标 origin 选头，
 * 跨源跳转不得携带同源凭据。
 */
class EmbyStreamProbeRedirectTest {

    private fun request(streamUrl: String) = MediaPlaybackRequest(
        url = streamUrl,
        title = "Movie",
        itemId = "1",
        // MoviePilot 服务与 Emby 不同源：服务端凭据不应出现在任何一跳。
        originUrl = "https://mp.example.com",
        sameOriginHeaders = mapOf(
            "Authorization" to "Bearer mp-token",
            "Cookie" to "session=mp-cookie",
            "User-Agent" to "MoviePilot",
        ),
        streamHeaders = mapOf("X-Emby-Token" to "emby-token"),
    )

    @Test
    fun crossOriginRedirectDropsCredentialsOnSecondHop() {
        MockWebServer().use { external ->
            MockWebServer().use { emby ->
                external.enqueue(MockResponse().setResponseCode(200).setBody("""{"MediaSources":[]}"""))
                emby.enqueue(
                    MockResponse().setResponseCode(302)
                        .addHeader("Location", external.url("/Items/1/PlaybackInfo").toString()),
                )
                val probeUrl = emby.url("/emby/Items/1/PlaybackInfo").toString()
                val json = fetchProbeJson(request(emby.url("/emby/Videos/1/stream").toString()), probeUrl)
                assertNotNull(json)

                val firstHop = emby.takeRequest(5, TimeUnit.SECONDS)!!
                // 首跳与 Emby origin 同源：流式令牌可以带，但 MoviePilot 凭据不行。
                assertEquals("emby-token", firstHop.getHeader("X-Emby-Token"))
                assertNull(firstHop.getHeader("Authorization"))
                assertNull(firstHop.getHeader("Cookie"))

                val secondHop = external.takeRequest(5, TimeUnit.SECONDS)!!
                // 跨源跳转后：敏感头全部剥离，非敏感头保留。
                assertNull(secondHop.getHeader("Authorization"))
                assertNull(secondHop.getHeader("Cookie"))
                assertNull(secondHop.getHeader("X-Emby-Token"))
                assertEquals("MoviePilot", secondHop.getHeader("User-Agent"))
            }
        }
    }

    @Test
    fun sameOriginRedirectKeepsStreamToken() {
        MockWebServer().use { emby ->
            emby.enqueue(
                MockResponse().setResponseCode(302).addHeader("Location", "/emby/Items/1/real"),
            )
            emby.enqueue(MockResponse().setResponseCode(200).setBody("""{"MediaSources":[]}"""))
            val probeUrl = emby.url("/emby/Items/1/PlaybackInfo").toString()
            val json = fetchProbeJson(request(emby.url("/emby/Videos/1/stream").toString()), probeUrl)
            assertNotNull(json)
            emby.takeRequest(5, TimeUnit.SECONDS)!!
            val secondHop = emby.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/emby/Items/1/real", secondHop.path)
            assertEquals("emby-token", secondHop.getHeader("X-Emby-Token"))
        }
    }

    @Test
    fun redirectLoopStopsAfterLimit() {
        MockWebServer().use { emby ->
            repeat(8) {
                emby.enqueue(
                    MockResponse().setResponseCode(302).addHeader("Location", "/emby/Items/1/PlaybackInfo"),
                )
            }
            val probeUrl = emby.url("/emby/Items/1/PlaybackInfo").toString()
            val json = fetchProbeJson(request(emby.url("/emby/Videos/1/stream").toString()), probeUrl)
            assertNull(json)
            // 首跳 + 最多 5 次跳转，超出后立即放弃，不会无限请求。
            assertTrue(emby.requestCount in 1..6)
        }
    }
}
