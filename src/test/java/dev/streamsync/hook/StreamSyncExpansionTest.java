package dev.streamsync.hook;

import dev.streamsync.model.LiveSource;
import dev.streamsync.model.Streamer;
import dev.streamsync.storage.DataStore;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamSyncExpansionTest {

    @TempDir
    Path tempDir;

    private static OfflinePlayer offlinePlayer(UUID uuid, String name) {
        return (OfflinePlayer) Proxy.newProxyInstance(
                OfflinePlayer.class.getClassLoader(),
                new Class<?>[]{OfflinePlayer.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uuid;
                    case "getName" -> name;
                    default -> null;
                });
    }

    @Test
    void onRequestHandlesNullParamsSafely() {
        DataStore store = new DataStore(tempDir.resolve("data.yml"), Logger.getLogger("ExpansionTest"));
        StreamSyncExpansion expansion = new StreamSyncExpansion("StreamSync", "1.0.0", () -> store, () -> "[LIVE]");

        assertDoesNotThrow(() -> expansion.onRequest(null, null));
        assertNull(expansion.onRequest(null, null));
        assertNull(expansion.onRequest(null, ""));
        assertNull(expansion.onRequest(null, "unknown_key"));
    }

    @Test
    void resolvesAllEightStreamSyncPlaceholdersForLiveAndOfflineStreamers() {
        DataStore store = new DataStore(tempDir.resolve("data.yml"), Logger.getLogger("ExpansionTest"));
        UUID liveId = UUID.randomUUID();
        Streamer live = store.getOrCreate(liveId, "LivePlayer");
        live.setDisplayName("LiveDisplay");
        live.setChannelUrl("https://www.youtube.com/@liveplayer");
        live.setLive(true);
        live.setSource(LiveSource.AUTO);
        live.setStreamUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        live.setStreamTitle("Coding Stream & Chill");
        live.setLiveSince(System.currentTimeMillis() - 125_000L);

        UUID offlineId = UUID.randomUUID();
        Streamer offline = store.getOrCreate(offlineId, "OfflinePlayer");
        offline.setDisplayName("OfflineDisplay");
        offline.setChannelUrl("https://www.youtube.com/@offline");

        UUID unknownId = UUID.randomUUID();

        StreamSyncExpansion expansion = new StreamSyncExpansion("StreamSync", "1.0.0", () -> store, () -> "&c[LIVE]");
        OfflinePlayer liveOp = offlinePlayer(liveId, "LivePlayer");
        OfflinePlayer offlineOp = offlinePlayer(offlineId, "OfflinePlayer");
        OfflinePlayer unknownOp = offlinePlayer(unknownId, "UnknownMC");

        assertEquals("streamsync", expansion.getIdentifier());
        assertEquals("StreamSync", expansion.getAuthor());
        assertEquals("1.0.0", expansion.getVersion());

        // Live streamer (%streamsync_*%)
        assertEquals("&c[LIVE]", expansion.onRequest(liveOp, "tag"));
        assertEquals("LIVE", expansion.onRequest(liveOp, "status"));
        assertEquals("true", expansion.onRequest(liveOp, "is_live"));
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", expansion.onRequest(liveOp, "url"));
        assertEquals("LiveDisplay", expansion.onRequest(liveOp, "name"));
        assertEquals("1", expansion.onRequest(liveOp, "live_count"));
        assertEquals("Coding Stream & Chill", expansion.onRequest(liveOp, "TITLE"));
        String uptime = expansion.onRequest(liveOp, "uptime");
        assertTrue(uptime.equals("2m") || uptime.endsWith("m"), "Unexpected uptime: " + uptime);

        // Offline registered streamer
        assertEquals("", expansion.onRequest(offlineOp, "tag"));
        assertEquals("OFFLINE", expansion.onRequest(offlineOp, "status"));
        assertEquals("false", expansion.onRequest(offlineOp, "is_live"));
        assertEquals("https://www.youtube.com/@offline", expansion.onRequest(offlineOp, "url"));
        assertEquals("OfflineDisplay", expansion.onRequest(offlineOp, "name"));
        assertEquals("", expansion.onRequest(offlineOp, "title"));
        assertEquals("", expansion.onRequest(offlineOp, "uptime"));

        // Unregistered player & null player
        assertEquals("UnknownMC", expansion.onRequest(unknownOp, "name"));
        assertEquals("", expansion.onRequest(unknownOp, "url"));
        assertEquals("", expansion.onRequest(null, "name"));
        assertEquals("OFFLINE", expansion.onRequest(null, "status"));
        assertEquals("1", expansion.onRequest(null, "Live_Count"));
    }
}
