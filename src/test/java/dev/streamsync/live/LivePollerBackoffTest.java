package dev.streamsync.live;

import dev.streamsync.config.PluginConfig;
import dev.streamsync.hook.DiscordWebhookNotifier;
import dev.streamsync.hook.LiveTagHook;
import dev.streamsync.model.Streamer;
import dev.streamsync.storage.DataStore;
import dev.streamsync.text.TextService;
import dev.streamsync.youtube.LiveCheckResult;
import dev.streamsync.youtube.YouTubeLiveChecker;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LivePollerBackoffTest {

    @TempDir
    Path tempDir;

    @Test
    void stoppedPollerDiscardsInFlightCheckResult() {
        try (PollerHarness h = new PollerHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Streamer s = h.store.getOrCreate(id, "Alice");
            s.setChannelUrl("https://www.youtube.com/@alice");

            CompletableFuture<LiveCheckResult> inFlight = new CompletableFuture<>();
            LivePoller poller = new LivePoller(h, url -> inFlight, h.nowMillis::get);
            poller.checkNow(id);

            // Stop poller (simulating /streamsync reload or disable) before HTTP completes
            poller.stop();
            inFlight.complete(LiveCheckResult.live("vid12345678", "Should be discarded"));
            h.flushMainTasks();

            assertFalse(s.isLive(), "BUG-05: stopped poller must discard stale in-flight results");
            assertTrue(h.mainQueue.isEmpty());
        }
    }

    @Test
    void stoppedPollerInsideQueuedMainTaskStillDiscardsResult() {
        try (PollerHarness h = new PollerHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Streamer s = h.store.getOrCreate(id, "Alice");
            s.setChannelUrl("https://www.youtube.com/@alice");

            LivePoller poller = new LivePoller(
                    h, url -> CompletableFuture.completedFuture(LiveCheckResult.live("vid12345678")), h.nowMillis::get);
            poller.checkNow(id);

            // Main-thread task was already scheduled; stop() happens before the main thread runs it
            assertFalse(h.mainQueue.isEmpty());
            poller.stop();
            h.flushMainTasks();

            assertFalse(s.isLive(), "BUG-05: main-thread callback must check stopped before applying result");
        }
    }

    @Test
    void http429RetryAfterAndErrorStreakApplyBoundedBackoff() {
        try (PollerHarness h = new PollerHarness(tempDir.resolve("data.yml"))) {
            UUID id1 = UUID.randomUUID();
            Streamer s1 = h.store.getOrCreate(id1, "One");
            s1.setChannelUrl("https://www.youtube.com/@one");

            UUID id2 = UUID.randomUUID();
            Streamer s2 = h.store.getOrCreate(id2, "Two");
            s2.setChannelUrl("https://www.youtube.com/@two");

            AtomicInteger checksForOne = new AtomicInteger();
            AtomicInteger checksForTwo = new AtomicInteger();
            Queue<LiveCheckResult> queueOne = new ArrayDeque<>(List.of(
                    LiveCheckResult.error("HTTP 429 (rate limited)", 120),
                    LiveCheckResult.error("timeout 1"),
                    LiveCheckResult.error("timeout 2")
            ));

            LivePoller poller = new LivePoller(h, url -> {
                if (url.contains("@one")) {
                    checksForOne.incrementAndGet();
                    LiveCheckResult next = queueOne.poll();
                    return CompletableFuture.completedFuture(next != null ? next : LiveCheckResult.notLive("ok"));
                }
                checksForTwo.incrementAndGet();
                return CompletableFuture.completedFuture(LiveCheckResult.notLive("ok"));
            }, h.nowMillis::get);

            // t = 0: initial poll -> @one gets 429 with Retry-After: 120s
            poller.pollAll();
            h.flushMainTasks();
            assertEquals(1, checksForOne.get());
            assertEquals(1, checksForTwo.get());

            // t = +60s: still within 120s global cooldown -> neither target should be checked
            h.nowMillis.addAndGet(60_000L);
            poller.pollAll();
            h.flushMainTasks();
            assertEquals(1, checksForOne.get(), "BUG-05: 429 Retry-After must pause polling during global cooldown");
            assertEquals(1, checksForTwo.get(), "BUG-05: 429 global cooldown must pause polling for all targets");

            // t = +120s: global cooldown expired -> both polled; @one gets ERROR (streak=2 -> 120s backoff)
            h.nowMillis.addAndGet(60_000L);
            poller.pollAll();
            h.flushMainTasks();
            assertEquals(2, checksForOne.get());
            assertEquals(2, checksForTwo.get());

            // t = +180s (+60s): @one has streak=2 -> 120s backoff so skipped; @two is healthy so polled
            h.nowMillis.addAndGet(60_000L);
            poller.pollAll();
            h.flushMainTasks();
            assertEquals(2, checksForOne.get(), "BUG-05: per-target exponential backoff must skip @one");
            assertEquals(3, checksForTwo.get());

            // t = +240s (+120s from last error): @one backoff expired -> polled again
            h.nowMillis.addAndGet(60_000L);
            poller.pollAll();
            h.flushMainTasks();
            assertEquals(3, checksForOne.get());
            assertEquals(4, checksForTwo.get());
        }
    }

    @Test
    void retryAfterIsClampedToMaxBackoffAndCheckNowResetsBackoff() {
        try (PollerHarness h = new PollerHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Streamer s = h.store.getOrCreate(id, "Clamped");
            s.setChannelUrl("https://www.youtube.com/@clamped");

            AtomicInteger checks = new AtomicInteger();
            LivePoller poller = new LivePoller(h, url -> {
                int count = checks.incrementAndGet();
                if (count == 1) {
                    return CompletableFuture.completedFuture(LiveCheckResult.error("HTTP 429 (rate limited)", 99_999));
                }
                return CompletableFuture.completedFuture(LiveCheckResult.notLive("ok"));
            }, h.nowMillis::get);

            long t0 = h.nowMillis.get();
            poller.pollAll();
            h.flushMainTasks();

            // maxBackoffSeconds = 600 -> Retry-After 99999 clamped to 600s
            assertEquals(t0 + 600_000L, poller.globalCooldownUntilMillis());
            assertEquals(t0 + 600_000L, poller.nextAllowedAtMillis(id));

            // checkNow clears per-target backoff immediately
            poller.checkNow(id);
            h.flushMainTasks();
            assertEquals(2, checks.get());
            assertEquals(0L, poller.nextAllowedAtMillis(id));
        }
    }

    @Test
    void computeBackoffSecondsFollowsExponentialScheduleCappedAtMax() {
        assertEquals(60L, LivePoller.computeBackoffSeconds(60, 600, 1));
        assertEquals(120L, LivePoller.computeBackoffSeconds(60, 600, 2));
        assertEquals(240L, LivePoller.computeBackoffSeconds(60, 600, 3));
        assertEquals(480L, LivePoller.computeBackoffSeconds(60, 600, 4));
        assertEquals(600L, LivePoller.computeBackoffSeconds(60, 600, 5));
        assertEquals(600L, LivePoller.computeBackoffSeconds(60, 600, 15));
    }

    private static final class PollerHarness implements PlatformPort, AutoCloseable {
        final Logger logger = Logger.getLogger("LivePollerBackoffTest");
        final DataStore store;
        final PluginConfig config;
        final TextService text;
        final LiveManager liveManager;
        final Queue<Runnable> mainQueue = new ArrayDeque<>();
        final AtomicLong nowMillis = new AtomicLong(1_000_000L);

        PollerHarness(Path dataFile) {
            this.store = new DataStore(dataFile, logger);
            PluginConfig.Detection detection = new PluginConfig.Detection(
                    true, 60, 15, 3, 2,
                    "UA", "en-US", "", false, 600, 4_194_304);
            PluginConfig.Announcements announcements = new PluginConfig.Announcements(
                    false, List.of(), false, null, false, 25, List.of(), false, List.of());
            PluginConfig.ChatLink chatLink = new PluginConfig.ChatLink("", "", "", "", "");
            PluginConfig.Gui gui = new PluginConfig.Gui(
                    "Title", 54, Material.GRAY_STAINED_GLASS_PANE,
                    "<player>", List.of(), "<player>", List.of(), List.of(),
                    "Prev", "Next", "Info", List.of(), "", "");
            PluginConfig.LuckPermsSettings lp = new PluginConfig.LuckPermsSettings(
                    false, PluginConfig.LuckPermsSettings.Mode.GROUP, "streamsync_live", true,
                    "", 1000, "", 1000, "", 1000, "", 1000);
            this.config = new PluginConfig(
                    "[SS] ", " [LIVE]", PluginConfig.TagFormat.LEGACY_AMPERSAND,
                    detection, true, 300, 0,
                    announcements, chatLink, gui, lp, Map.of(),
                    PluginConfig.DiscordSettings.disabledDefaults());
            this.text = new TextService(() -> config, c -> { });
            this.liveManager = new LiveManager(this);
        }

        void flushMainTasks() {
            while (!mainQueue.isEmpty()) {
                mainQueue.poll().run();
            }
        }

        @Override
        public void close() {
            store.shutdown();
        }

        @Override
        public PluginConfig config() {
            return config;
        }

        @Override
        public DataStore store() {
            return store;
        }

        @Override
        public TextService text() {
            return text;
        }

        @Override
        public LiveTagHook tagHook() {
            return new LiveTagHook() {
                @Override
                public CompletableFuture<Void> apply(UUID uuid, boolean live) {
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public String describe() {
                    return "noop";
                }
            };
        }

        @Override
        public YouTubeLiveChecker checker() {
            return null;
        }

        @Override
        public DiscordWebhookNotifier discordNotifier() {
            return null;
        }

        @Override
        public LiveManager liveManager() {
            return liveManager;
        }

        @Override
        public LivePoller poller() {
            return null;
        }

        @Override
        public Logger logger() {
            return logger;
        }

        @Override
        public boolean isPluginEnabled() {
            return true;
        }

        @Override
        public Collection<? extends Player> onlinePlayers() {
            return List.of();
        }

        @Override
        public Player getPlayer(UUID uuid) {
            return null;
        }

        @Override
        public void playSoundToOnline(Sound sound) {
        }

        @Override
        public TaskHandle runTask(Runnable task) {
            mainQueue.add(task);
            return () -> mainQueue.remove(task);
        }

        @Override
        public TaskHandle runTaskLater(Runnable task, long delayTicks) {
            return () -> { };
        }

        @Override
        public TaskHandle runTaskTimer(Runnable task, long delayTicks, long periodTicks) {
            return () -> { };
        }

        @Override
        public TaskHandle runTaskTimerAsynchronously(Runnable task, long delayTicks, long periodTicks) {
            return () -> { };
        }

        @Override
        public List<OpenGuiView> openGuis() {
            return List.of();
        }
    }
}
