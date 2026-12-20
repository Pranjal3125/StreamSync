package dev.streamsync.storage;

import dev.streamsync.model.Streamer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void loadWithMalformedYamlPreservesExistingDataAndCreatesBackup() throws Exception {
        Path file = tempDir.resolve("data.yml");
        Logger logger = Logger.getLogger("DataStoreTest");
        UUID id = UUID.randomUUID();

        DataStore store = new DataStore(file, logger);
        Streamer s = store.getOrCreate(id, "Tester");
        s.setChannelUrl("https://www.youtube.com/@tester");
        store.shutdown();

        String brokenYaml = "streamers:\n  bad: [unclosed\n";
        Files.writeString(file, brokenYaml, StandardCharsets.UTF_8);

        DataStore reloaded = new DataStore(file, logger);
        reloaded.getOrCreate(id, "Tester").setChannelUrl("https://www.youtube.com/@tester");
        reloaded.load();

        assertNotNull(reloaded.get(id), "In-memory streamers must be preserved when YAML is malformed");
        assertEquals("https://www.youtube.com/@tester", reloaded.get(id).channelUrl());

        List<Path> backups;
        try (var stream = Files.list(tempDir)) {
            backups = stream.filter(p -> p.getFileName().toString().startsWith("data.yml.corrupt-")).toList();
        }
        assertFalse(backups.isEmpty(), "Expected a .corrupt-<timestamp> backup of malformed data.yml");
        assertEquals(brokenYaml, Files.readString(backups.get(0), StandardCharsets.UTF_8));

        reloaded.shutdown();
        String finalDisk = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(finalDisk.contains(id.toString()), "Valid streamers must not be wiped on shutdown");
    }

    @Test
    void loadColdStartupMalformedYamlDoesNotWipeFileOnShutdown() throws Exception {
        Path file = tempDir.resolve("data.yml");
        Logger logger = Logger.getLogger("DataStoreTest");
        String brokenYaml = "streamers:\n  bad: [unclosed\n";
        Files.writeString(file, brokenYaml, StandardCharsets.UTF_8);

        DataStore store = new DataStore(file, logger);
        store.load();
        assertTrue(store.all().isEmpty());

        store.shutdown();
        assertEquals(brokenYaml, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void roundTripsStreamTitleAndSupportsLegacySchemaAndRemove() throws Exception {
        Path file = tempDir.resolve("data.yml");
        Logger logger = Logger.getLogger("DataStoreTest");
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();

        // Legacy data.yml without stream-title
        String legacy = """
                streamers:
                  %s:
                    name: LegacyUser
                    display-name: LegacyUser
                    channel: https://www.youtube.com/@legacy
                    live: true
                    source: AUTO
                    manual-override: false
                    stream-url: https://www.youtube.com/watch?v=dQw4w9WgXcQ
                    live-since: 123456789
                    suppressed-until: 0
                """.formatted(id1);
        Files.writeString(file, legacy, StandardCharsets.UTF_8);

        DataStore store = new DataStore(file, logger);
        store.load();
        Streamer s1 = store.get(id1);
        assertNotNull(s1);
        assertTrue(s1.isLive());
        assertNull(s1.streamTitle());

        s1.setStreamTitle("Live Q&A Session");
        Streamer s2 = store.getOrCreate(id2, "SecondUser");
        s2.setChannelUrl("https://www.youtube.com/@second");
        store.shutdown();

        DataStore reopened = new DataStore(file, logger);
        reopened.load();
        assertEquals("Live Q&A Session", reopened.get(id1).streamTitle());
        assertEquals(2, reopened.all().size());

        assertTrue(reopened.remove(id2));
        assertFalse(reopened.remove(id2));
        assertNull(reopened.get(id2));
        reopened.shutdown();
    }
}
