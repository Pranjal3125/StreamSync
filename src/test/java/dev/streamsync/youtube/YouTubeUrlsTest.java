package dev.streamsync.youtube;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YouTubeUrlsTest {

    @Test
    void parseChannelRejectsBareDomainsAndUnsafeUriAuthority() {
        assertEquals(Optional.empty(), YouTubeUrls.parseChannel("youtube.com"));
        assertEquals(Optional.empty(), YouTubeUrls.parseChannel("www.youtube.com"));
        assertEquals(Optional.empty(), YouTubeUrls.parseChannel("m.youtube.com"));
        assertEquals(Optional.empty(), YouTubeUrls.parseChannel("youtu.be"));
        assertEquals(Optional.empty(), YouTubeUrls.parseChannel("twitch.tv"));
        assertEquals(Optional.empty(), YouTubeUrls.parseChannel("https://user:pass@www.youtube.com/@handle"));
        assertEquals(Optional.empty(), YouTubeUrls.parseChannel("https://www.youtube.com:8080/@handle"));
        assertEquals(Optional.empty(), YouTubeUrls.parseChannel("ftp://www.youtube.com/@handle"));
    }

    @Test
    void parseChannelAcceptsValidHandlesIdsAndUrls() {
        assertEquals(Optional.of("https://www.youtube.com/@TestHandle"),
                YouTubeUrls.parseChannel("@TestHandle"));
        assertEquals(Optional.of("https://www.youtube.com/@mr.beast"),
                YouTubeUrls.parseChannel("mr.beast"));
        assertEquals(Optional.of("https://www.youtube.com/channel/UC1234567890123456789012"),
                YouTubeUrls.parseChannel("UC1234567890123456789012"));
        assertEquals(Optional.of("https://www.youtube.com/@TestHandle"),
                YouTubeUrls.parseChannel("youtube.com/@TestHandle"));
        assertEquals(Optional.of("https://www.youtube.com/@TestHandle"),
                YouTubeUrls.parseChannel("https://m.youtube.com/@TestHandle/live"));
        assertEquals(Optional.of("https://www.youtube.com/c/LegacyName"),
                YouTubeUrls.parseChannel("https://www.youtube.com/c/LegacyName"));
    }

    @Test
    void normalizeStreamUrlRejectsBareHomepagesAndPortsAndSupportsSubdomainsAndVPath() {
        assertEquals(Optional.empty(), YouTubeUrls.normalizeStreamUrl("https://www.youtube.com"));
        assertEquals(Optional.empty(), YouTubeUrls.normalizeStreamUrl("https://youtu.be/"));
        assertEquals(Optional.empty(), YouTubeUrls.normalizeStreamUrl("https://www.youtube.com:8080/watch?v=dQw4w9WgXcQ"));
        assertEquals(Optional.empty(), YouTubeUrls.normalizeStreamUrl("https://user:pass@www.youtube.com/watch?v=dQw4w9WgXcQ"));
        assertEquals(Optional.empty(), YouTubeUrls.normalizeStreamUrl("https://twitch.tv/streamer"));

        assertEquals(Optional.of("https://studio.youtube.com/watch?v=dQw4w9WgXcQ"),
                YouTubeUrls.normalizeStreamUrl("studio.youtube.com/watch?v=dQw4w9WgXcQ"));
        assertEquals(Optional.of("https://youtu.be/dQw4w9WgXcQ"),
                YouTubeUrls.normalizeStreamUrl("http://youtu.be/dQw4w9WgXcQ"));

        assertTrue(YouTubeUrls.looksLikeUrl("studio.youtube.com/watch?v=dQw4w9WgXcQ"));
        assertTrue(YouTubeUrls.looksLikeUrl("music.youtube.com/watch?v=dQw4w9WgXcQ"));
        assertTrue(YouTubeUrls.looksLikeUrl("twitch.tv/someone"));
        assertFalse(YouTubeUrls.looksLikeUrl("Mr.Beast"));
        assertFalse(YouTubeUrls.looksLikeUrl("CoolStreamer"));

        assertEquals("dQw4w9WgXcQ", YouTubeUrls.extractVideoId("https://www.youtube.com/v/dQw4w9WgXcQ"));
        assertEquals("dQw4w9WgXcQ", YouTubeUrls.extractVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
        assertEquals("dQw4w9WgXcQ", YouTubeUrls.extractVideoId("https://youtu.be/dQw4w9WgXcQ"));
        assertEquals("dQw4w9WgXcQ", YouTubeUrls.extractVideoId("https://www.youtube.com/live/dQw4w9WgXcQ"));
    }
}
