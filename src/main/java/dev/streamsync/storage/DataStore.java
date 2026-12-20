package dev.streamsync.storage;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.model.LiveSource;
import dev.streamsync.model.Streamer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Persistent data.yml storage. Serialization happens on the main thread, disk writes happen on a dedicated
 * single IO thread (ordered, atomic temp-file + move) so the server tick is never blocked by disk IO.
 */
public final class DataStore {

    private final Logger logger;
    private final Path file;
    private final Map<UUID, Streamer> streamers = new ConcurrentHashMap<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "StreamSync-IO");
        t.setDaemon(true);
        return t;
    });
    private final Object writeLock = new Object();
    private volatile boolean skipSaveOnEmptyCorruptLoad;

    public DataStore(StreamSyncPlugin plugin) {
        this(plugin.getDataFolder().toPath().resolve("data.yml"), plugin.getLogger());
    }

    public DataStore(Path file, Logger logger) {
        this.file = file;
        this.logger = logger != null ? logger : Logger.getLogger(DataStore.class.getName());
    }

    public void load() {
        if (!Files.exists(file)) {
            streamers.clear();
            skipSaveOnEmptyCorruptLoad = false;
            return;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            yaml.loadFromString(raw);
        } catch (IOException | InvalidConfigurationException e) {
            Path backup = backupCorruptFile();
            if (streamers.isEmpty()) {
                skipSaveOnEmptyCorruptLoad = true;
            }
            logger.log(Level.SEVERE,
                    "Failed to parse " + file.getFileName() + " - preserving in-memory data"
                            + (backup != null ? " and backed up corrupt file to " + backup.getFileName() : "") + ".",
                    e);
            return;
        }

        skipSaveOnEmptyCorruptLoad = false;
        streamers.clear();
        ConfigurationSection root = yaml.getConfigurationSection("streamers");
        if (root == null) {
            return;
        }
        for (String key : root.getKeys(false)) {
            UUID uuid;
            try {
                uuid = UUID.fromString(key);
            } catch (IllegalArgumentException e) {
                logger.warning("Skipping invalid UUID in data.yml: " + key);
                continue;
            }
            ConfigurationSection sec = root.getConfigurationSection(key);
            if (sec == null) {
                continue;
            }
            Streamer s = new Streamer(uuid);
            s.setLastKnownName(blankToNull(sec.getString("name")));
            s.setDisplayName(blankToNull(sec.getString("display-name")));
            s.setChannelUrl(blankToNull(sec.getString("channel")));

            boolean live = sec.getBoolean("live", false);
            String streamUrl = blankToNull(sec.getString("stream-url"));
            if (live && streamUrl != null) {
                LiveSource source = parseSource(sec.getString("source"), sec.getBoolean("manual-override", false));
                s.setLive(true);
                s.setSource(source);
                s.setStreamUrl(streamUrl);
                s.setStreamTitle(blankToNull(sec.getString("stream-title")));
                s.setLiveSince(sec.getLong("live-since", System.currentTimeMillis()));
            }
            s.setSuppressedVideoId(blankToNull(sec.getString("suppressed-video-id")));
            s.setSuppressedUntil(sec.getLong("suppressed-until", 0L));
            streamers.put(uuid, s);
        }
    }

    private Path backupCorruptFile() {
        try {
            Path backup = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
            return backup;
        } catch (IOException ex) {
            logger.log(Level.WARNING, "Could not create corrupt backup for " + file.getFileName(), ex);
            return null;
        }
    }

    public Streamer get(UUID uuid) {
        return streamers.get(uuid);
    }

    public Streamer getOrCreate(UUID uuid, String playerName) {
        skipSaveOnEmptyCorruptLoad = false;
        return streamers.computeIfAbsent(uuid, id -> {
            Streamer s = new Streamer(id);
            s.setLastKnownName(playerName);
            s.setDisplayName(playerName);
            return s;
        });
    }

    public boolean remove(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        boolean removed = streamers.remove(uuid) != null;
        if (removed) {
            skipSaveOnEmptyCorruptLoad = false;
        }
        return removed;
    }

    /** Snapshot copy - safe to iterate while modifying state. */
    public List<Streamer> all() {
        return List.copyOf(streamers.values());
    }

    public long liveCount() {
        return streamers.values().stream().filter(Streamer::isLive).count();
    }

    /** Serializes now (call on main thread) and writes asynchronously. */
    public void saveAsync() {
        if (skipSaveOnEmptyCorruptLoad && streamers.isEmpty()) {
            return;
        }
        String data = serialize();
        if (io.isShutdown()) {
            write(data);
            return;
        }
        try {
            io.execute(() -> write(data));
        } catch (Exception e) {
            write(data);
        }
    }

    /** Blocks until all queued writes are flushed (max 5 seconds). */
    public void awaitPendingWrites() {
        if (io.isShutdown()) {
            return;
        }
        try {
            io.submit(() -> { }).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Timed out waiting for data.yml writes", e);
        }
    }

    /** Flushes queued writes, stops the IO thread and performs a final synchronous save. */
    public void shutdown() {
        io.shutdown();
        try {
            if (!io.awaitTermination(5, TimeUnit.SECONDS)) {
                io.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (skipSaveOnEmptyCorruptLoad && streamers.isEmpty()) {
            return;
        }
        write(serialize());
    }

    private String serialize() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().setHeader(List.of(
                "StreamSync data - managed by the plugin.",
                "Edit only while the server is stopped, or run /streamsync reload afterwards."));
        List<Streamer> sorted = all().stream()
                .sorted(Comparator.comparing(s -> s.uuid().toString()))
                .toList();
        yaml.createSection("streamers");
        for (Streamer s : sorted) {
            String base = "streamers." + s.uuid();
            yaml.set(base + ".name", s.lastKnownName());
            yaml.set(base + ".display-name", s.displayName());
            yaml.set(base + ".channel", s.channelUrl());
            yaml.set(base + ".live", s.isLive());
            yaml.set(base + ".source", s.source().name());
            yaml.set(base + ".manual-override", s.isManualOverride());
            yaml.set(base + ".stream-url", s.isLive() ? s.streamUrl() : null);
            yaml.set(base + ".stream-title", s.isLive() ? s.streamTitle() : null);
            yaml.set(base + ".live-since", s.isLive() ? s.liveSince() : 0L);
            yaml.set(base + ".suppressed-video-id", s.suppressedVideoId());
            yaml.set(base + ".suppressed-until", s.suppressedUntil());
        }
        return yaml.saveToString();
    }

    private void write(String data) {
        synchronized (writeLock) {
            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(tmp, data, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                logger.log(Level.SEVERE, "Could not save data.yml", e);
            }
        }
    }

    private static LiveSource parseSource(String raw, boolean manualOverride) {
        if (raw != null) {
            try {
                LiveSource src = LiveSource.valueOf(raw.trim().toUpperCase(Locale.ROOT));
                if (src != LiveSource.NONE) {
                    return src;
                }
            } catch (IllegalArgumentException ignored) {
                // fall through
            }
        }
        return manualOverride ? LiveSource.MANUAL : LiveSource.AUTO;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
