package dev.streamsync;

import dev.streamsync.hook.DiscordWebhookNotifier;
import dev.streamsync.youtube.LiveCheckResult;
import dev.streamsync.youtube.YouTubeLiveChecker;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Gate 2 empirical regression tests for bugs discovered during adversarial probing.
 */
class ChallengerRegressionTest {

    @Test
    void ytInitialDataMentioningPlayerResponseBeforeRealObjectMustNotBreakLiveDetection() {
        String html = """
                <html><head>
                <link rel="canonical" href="https://www.youtube.com/watch?v=real1234567">
                <script>var ytInitialData = {"contents":{"text":"See ytInitialPlayerResponse = {fake} in description"}};</script>
                <script>var ytInitialPlayerResponse = {"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"real1234567","title":"Real Live Stream","isLive":true}};</script>
                </head></html>
                """;

        LiveCheckResult res = YouTubeLiveChecker.parse(html);
        assertEquals(LiveCheckResult.Status.LIVE, res.status(),
                "Expected LIVE from real ytInitialPlayerResponse even when ytInitialData mentions ytInitialPlayerResponse = {...}");
        assertEquals("real1234567", res.videoId());
        assertEquals("Real Live Stream", res.title());
    }

    @Test
    void discordWebhookUrlValidatorMustRejectEncodedDotSegmentTraversal() {
        assertFalse(
                DiscordWebhookNotifier.isValidWebhookUrl("https://discord.com/api/webhooks/123/%2e%2e/users/@me"),
                "URL-encoded path traversal (%2e%2e) must be rejected");
        assertFalse(
                DiscordWebhookNotifier.isValidWebhookUrl("https://discord.com/api/webhooks/123/%2E%2E/users/@me"),
                "Uppercase URL-encoded path traversal (%2E%2E) must be rejected");
    }

    @Test
    void streamSyncCommandHelpMustNotContainHtmlEntityAmpInMiniMessageTemplate() throws IOException {
        Path cmdFile = Path.of("src/main/java/dev/streamsync/command/StreamSyncCommand.java");
        String src = Files.readString(cmdFile, StandardCharsets.UTF_8);

        // MiniMessage does not decode HTML entities: "&amp;" renders literally as "&amp;" in chat.
        String renderedSample = PlainTextComponentSerializer.plainText().serialize(
                MiniMessage.miniMessage().deserialize("<white>view your live status &amp; check details</white>"));
        assertEquals("view your live status &amp; check details", renderedSample);

        assertFalse(src.contains("&amp;"),
                "StreamSyncCommand.java contains '&amp;' in a MiniMessage string, which renders literally as '&amp;' in chat");
    }
}
