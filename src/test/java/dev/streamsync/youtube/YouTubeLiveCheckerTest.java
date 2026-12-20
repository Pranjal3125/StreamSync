package dev.streamsync.youtube;

import com.sun.net.httpserver.HttpServer;
import dev.streamsync.config.PluginConfig;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YouTubeLiveCheckerTest {

    @Test
    void parsesReversedCanonicalAndOgMetaAttributes() {
        String html = """
                <html><head>
                <link data-foo='1' href='https://www.youtube.com/watch?v=dQw4w9WgXcQ' rel='canonical'>
                <meta content='https://www.youtube.com/watch?v=dQw4w9WgXcQ' property='og:url'>
                <script>var ytInitialPlayerResponse = {"videoDetails":{"videoId":"dQw4w9WgXcQ","title":"Live Test","isLive":true},"microformat":{"playerMicroformatRenderer":{"liveBroadcastDetails":{"isLiveNow":true}}}};</script>
                </head></html>
                """;
        LiveCheckResult res = YouTubeLiveChecker.parse(html);
        assertEquals(LiveCheckResult.Status.LIVE, res.status());
        assertEquals("dQw4w9WgXcQ", res.videoId());
        assertEquals("Live Test", res.title());
    }

    @Test
    void parsesLiveStreamWithLongDescriptionExceeding8000CharsAndTitleBeforeVideoId() {
        String longDesc = "x {braces} \\\"quoted\\\" ".repeat(450);
        String html = """
                <html><head>
                <link rel="canonical" href="https://www.youtube.com/watch?v=abc123XYZ00">
                <script>var ytInitialPlayerResponse = {"videoDetails":{"title":"My {Cool} \\"Live\\" Stream","shortDescription":"%s","videoId":"abc123XYZ00","isLive":true}};</script>
                </head></html>
                """.formatted(longDesc);
        LiveCheckResult res = YouTubeLiveChecker.parse(html);
        assertEquals(LiveCheckResult.Status.LIVE, res.status());
        assertEquals("abc123XYZ00", res.videoId());
        assertEquals("My {Cool} \"Live\" Stream", res.title());
    }

    @Test
    void fallsBackToOgTitleWhenVideoDetailsTitleMissing() {
        String html = """
                <html><head>
                <link rel="canonical" href="https://www.youtube.com/watch?v=abc123XYZ00">
                <meta content='Chill &amp; Build Stream' property='og:title'>
                <script>var ytInitialPlayerResponse = {"videoDetails":{"videoId":"abc123XYZ00","isLive":true}};</script>
                </head></html>
                """;
        LiveCheckResult res = YouTubeLiveChecker.parse(html);
        assertEquals(LiveCheckResult.Status.LIVE, res.status());
        assertEquals("Chill & Build Stream", res.title());
    }

    @Test
    void endedVodWithRecommendedSidebarIsLiveNowMustReturnNotLive() {
        String html = """
                <html><head>
                <link rel="canonical" href="https://www.youtube.com/watch?v=vod12345678">
                <script>var ytInitialPlayerResponse = {"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"vod12345678","title":"Past Broadcast","isLive":false}};</script>
                <script>var ytInitialData = {"contents":{"twoColumnWatchNextResults":{"secondaryResults":{"results":[{"compactVideoRenderer":{"videoId":"otherLive11","isLiveNow":true}}]}}}};</script>
                </head></html>
                """;
        LiveCheckResult res = YouTubeLiveChecker.parse(html);
        assertEquals(LiveCheckResult.Status.NOT_LIVE, res.status());
    }

    @Test
    void liveStreamWithUpcomingSidebarItemMustReturnLive() {
        String html = """
                <html><head>
                <link rel="canonical" href="https://www.youtube.com/watch?v=live1234567">
                <script>var ytInitialPlayerResponse = {"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"live1234567","title":"Active Stream","isLive":true}};</script>
                <script>var ytInitialData = {"contents":{"sidebar":{"isUpcoming":true}}};</script>
                </head></html>
                """;
        LiveCheckResult res = YouTubeLiveChecker.parse(html);
        assertEquals(LiveCheckResult.Status.LIVE, res.status());
        assertEquals("live1234567", res.videoId());
    }

    @Test
    void waitingRoomWithLiveStreamOfflineStatusMustReturnNotLive() {
        String html = """
                <html><head>
                <link rel="canonical" href="https://www.youtube.com/watch?v=wait1234567">
                <script>var ytInitialPlayerResponse = {"playabilityStatus":{"status":"LIVE_STREAM_OFFLINE","reason":"Live event will begin in a few moments."},"videoDetails":{"videoId":"wait1234567","title":"Waiting Room","isLive":true}};</script>
                </head></html>
                """;
        LiveCheckResult res = YouTubeLiveChecker.parse(html);
        assertEquals(LiveCheckResult.Status.NOT_LIVE, res.status());
    }

    @Test
    void loginRequiredAndBotWallsReturnError() {
        String loginHtml = """
                <html><head>
                <link rel="canonical" href="https://www.youtube.com/watch?v=priv1234567">
                <script>var ytInitialPlayerResponse = {"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm you're not a bot"}};</script>
                </head></html>
                """;
        LiveCheckResult loginRes = YouTubeLiveChecker.parse(loginHtml);
        assertEquals(LiveCheckResult.Status.ERROR, loginRes.status());

        String captchaHtml = "<html><body><div class='g-recaptcha'></div>Our systems have detected unusual traffic</body></html>";
        LiveCheckResult captchaRes = YouTubeLiveChecker.parse(captchaHtml);
        assertEquals(LiveCheckResult.Status.ERROR, captchaRes.status());
    }

    @Test
    void inlineConsentWallReturnsError() {
        String html = """
                <html><head><title>Before you continue to YouTube</title></head>
                <body><form action="https://consent.youtube.com/save"></form></body></html>
                """;
        LiveCheckResult res = YouTubeLiveChecker.parse(html);
        assertEquals(LiveCheckResult.Status.ERROR, res.status());
        assertTrue(res.detail().toLowerCase().contains("consent"), "Expected consent error detail, got: " + res.detail());
    }

    @Test
    void blankHeadersUseDefaultFallbacksAndHttp429HonorsRetryAfter() throws Exception {
        AtomicReference<String> seenUa = new AtomicReference<>();
        AtomicReference<String> seenLang = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/live", exchange -> {
            seenUa.set(exchange.getRequestHeaders().getFirst("User-Agent"));
            seenLang.set(exchange.getRequestHeaders().getFirst("Accept-Language"));
            byte[] body = ("<html><script>var ytInitialData = {\"channelMetadataRenderer\":{}};</script></html>")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/rate-limited", exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "45");
            byte[] body = "Too Many Requests".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(429, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            PluginConfig.Detection cfg = new PluginConfig.Detection(
                    true, 60, 5, 3, 2, "", "   ", "", false, 600, 4_194_304);
            try (YouTubeLiveChecker checker = new YouTubeLiveChecker(() -> cfg)) {
                LiveCheckResult result = checker.check("http://127.0.0.1:" + port + "/live").get();
                assertEquals(LiveCheckResult.Status.NOT_LIVE, result.status());
                assertNotNull(seenUa.get());
                assertFalse(seenUa.get().isBlank(), "User-Agent must not be blank");
                assertNotNull(seenLang.get());
                assertFalse(seenLang.get().isBlank(), "Accept-Language must not be blank");

                LiveCheckResult rateLimited = checker.check("http://127.0.0.1:" + port + "/rate-limited").get();
                assertEquals(LiveCheckResult.Status.ERROR, rateLimited.status());
                assertEquals(45, rateLimited.retryAfterSeconds());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void responseExceedingMaxBodyBytesIsAbortedWithLimitError() throws Exception {
        int maxBytes = 65_536;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/huge", exchange -> {
            // Send chunked response (length 0) exceeding maxBytes so Content-Length isn't relied upon alone
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = "A".repeat(8192).getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = exchange.getResponseBody()) {
                for (int i = 0; i < 20; i++) {
                    os.write(chunk);
                    os.flush();
                }
            } catch (Exception ignored) {
                // Expected when client cancels mid-stream
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            PluginConfig.Detection cfg = new PluginConfig.Detection(
                    true, 60, 5, 3, 2, "TestAgent", "en-US", "", false, 600, maxBytes);
            try (YouTubeLiveChecker checker = new YouTubeLiveChecker(() -> cfg)) {
                LiveCheckResult res = checker.check("http://127.0.0.1:" + port + "/huge").get();
                assertEquals(LiveCheckResult.Status.ERROR, res.status());
                assertEquals("Response exceeded max-body-bytes limit (" + maxBytes + ")", res.detail());
            }
        } finally {
            server.stop(0);
        }
    }
}
