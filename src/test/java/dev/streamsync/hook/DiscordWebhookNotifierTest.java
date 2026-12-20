package dev.streamsync.hook;

import com.sun.net.httpserver.HttpServer;
import dev.streamsync.config.PluginConfig.DiscordSettings;
import dev.streamsync.model.LiveSource;
import dev.streamsync.model.Streamer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordWebhookNotifierTest {

    @Test
    void validatesDiscordWebhookUrlsAgainstSsrfAndMisconfiguration() {
        assertTrue(DiscordWebhookNotifier.isValidWebhookUrl("https://discord.com/api/webhooks/123456789/token_abc"));
        assertTrue(DiscordWebhookNotifier.isValidWebhookUrl("https://discordapp.com/api/webhooks/123456789/token_abc"));
        assertTrue(DiscordWebhookNotifier.isValidWebhookUrl("https://ptb.discord.com/api/webhooks/123456789/token_abc"));
        assertTrue(DiscordWebhookNotifier.isValidWebhookUrl("https://canary.discord.com/api/webhooks/123456789/token_abc"));

        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl(null));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl(""));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("not a url"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("http://discord.com/api/webhooks/123/abc"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("http://127.0.0.1:8080/api/webhooks/123/abc"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("https://169.254.169.254/api/webhooks/123/abc"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("https://evil.example/api/webhooks/123/abc"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("https://user:pass@discord.com/api/webhooks/123/abc"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("https://discord.com:8443/api/webhooks/123/abc"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("https://discord.com/api/v10/users/@me"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("https://discord.com/api/webhooks/"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("https://discord.com/api/webhooks/123/"));
        assertFalse(DiscordWebhookNotifier.isValidWebhookUrl("https://discord.com/api/webhooks/../users/1"));
    }

    @Test
    void notifyStartSendsEscapedJsonAndStripsMiniMessageFormatting() throws IOException {
        List<String> bodies = new CopyOnWriteArrayList<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/webhooks/123/abc", exchange -> {
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();

        String webhookUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/webhooks/123/abc";
        DiscordSettings settings = new DiscordSettings(
                true, webhookUrl, "<bold>StreamBot</bold>", "", 0xFF3B3B,
                true, true,
                "<#FF3B3B><player></#FF3B3B> is LIVE!", "<title>\n<url>",
                "<player> ended", "Streamed for <uptime>.");

        Streamer s = new Streamer(UUID.randomUUID());
        s.setLastKnownName("Alice");
        s.setDisplayName("Alice \"Pro\" \\ 1");
        s.setLive(true);
        s.setSource(LiveSource.AUTO);
        s.setStreamUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        s.setStreamTitle("<red>Playing</red> \"Minecraft\"\nCo-op");
        s.setLiveSince(System.currentTimeMillis() - 125_000L);

        try (DiscordWebhookNotifier notifier = new DiscordWebhookNotifier(
                () -> settings, Logger.getLogger("DiscordTest"), u -> true)) {
            notifier.notifyStart(s).join();
            notifier.notifyEnd(s).join();
        } finally {
            server.stop(0);
        }

        assertEquals(2, bodies.size());
        assertEquals("application/json; charset=UTF-8", contentType.get());

        String startJson = bodies.get(0);
        assertTrue(startJson.contains("\"username\":\"StreamBot\""), startJson);
        assertTrue(startJson.contains("\"title\":\"Alice \\\"Pro\\\" \\\\ 1 is LIVE!\""), startJson);
        assertTrue(startJson.contains("<red>Playing</red> \\\"Minecraft\\\"\\nCo-op\\nhttps://www.youtube.com/watch?v=dQw4w9WgXcQ"), startJson);
        assertTrue(startJson.contains("\"color\":16726843"), startJson);

        String endJson = bodies.get(1);
        assertTrue(endJson.contains("\"title\":\"Alice \\\"Pro\\\" \\\\ 1 ended\""), endJson);
        assertTrue(endJson.contains("\"description\":\"Streamed for 2m.\""), endJson);
    }

    @Test
    void invalidWebhookUrlAndServerErrorsFailGracefullyWithoutThrowing() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/webhooks/123/err", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();

        String localUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/webhooks/123/err";
        Streamer s = new Streamer(UUID.randomUUID());
        s.setDisplayName("Bob");
        s.setLive(true);
        s.setStreamUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ");

        try {
            // Production validator blocks non-HTTPS loopback URL before any HTTP call is made
            DiscordSettings ssrfCfg = new DiscordSettings(
                    true, localUrl, "StreamSync", "", 0xFF3B3B,
                    true, false, "<player>", "<url>", "", "");
            try (DiscordWebhookNotifier prodNotifier = new DiscordWebhookNotifier(
                    () -> ssrfCfg, Logger.getLogger("DiscordTest"))) {
                assertDoesNotThrow(() -> prodNotifier.notifyStart(s).join());
            }
            assertEquals(0, requests.get());

            // Test validator allows local server; HTTP 500 does not throw
            try (DiscordWebhookNotifier errNotifier = new DiscordWebhookNotifier(
                    () -> ssrfCfg, Logger.getLogger("DiscordTest"), u -> true)) {
                assertDoesNotThrow(() -> errNotifier.notifyStart(s).join());
            }
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }
}
