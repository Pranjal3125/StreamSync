package dev.streamsync.live;

import dev.streamsync.command.StreamSyncCommand;
import dev.streamsync.config.PluginConfig;
import dev.streamsync.gui.StreamsGui;
import dev.streamsync.hook.DiscordWebhookNotifier;
import dev.streamsync.hook.LiveTagHook;
import dev.streamsync.model.LiveSource;
import dev.streamsync.model.Streamer;
import dev.streamsync.storage.DataStore;
import dev.streamsync.text.TextService;
import dev.streamsync.youtube.LiveCheckResult;
import dev.streamsync.youtube.YouTubeLiveChecker;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void startManualWithoutChannelOrUrlDoesNotCreateStreamerEntry() {
        try (TestHarness h = new TestHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Player player = fakePlayer(id, "Alice", h.sentToPlayer);

            LiveManager.ManualResult result = h.liveManager.startManual(player, "Alice", null);

            assertEquals(LiveManager.ManualResult.NO_URL, result);
            assertNull(h.store.get(id), "BUG-01: NO_URL must not leak an empty Streamer into DataStore");
        }
    }

    @Test
    void notLiveHiccupDoesNotClearOffSuppressionUntilOfflineConfirmationsReached() {
        try (TestHarness h = new TestHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Player player = fakePlayer(id, "Bob", h.sentToPlayer);
            Streamer s = h.store.getOrCreate(id, "Bob");
            s.setChannelUrl("https://www.youtube.com/@bob");

            // Go live via auto-detection
            h.liveManager.applyCheckResult(id, LiveCheckResult.live("vid11111111", "Stream 1"));
            assertTrue(s.isLive());

            // Turn off via /streamsync off -> suppresses vid11111111
            assertTrue(h.liveManager.stopByCommand(player));
            assertFalse(s.isLive());
            assertEquals("vid11111111", s.suppressedVideoId());

            // Single transient NOT_LIVE hiccup must NOT clear suppression when offlineConfirmations = 2
            h.liveManager.applyCheckResult(id, LiveCheckResult.notLive("transient hiccup"));
            h.liveManager.applyCheckResult(id, LiveCheckResult.live("vid11111111", "Stream 1"));
            assertFalse(s.isLive(), "BUG-06: single NOT_LIVE hiccup must not clear /streamsync off suppression");

            // Two consecutive NOT_LIVE results reach offlineConfirmations (2) and clear suppression
            h.liveManager.applyCheckResult(id, LiveCheckResult.notLive("offline 1"));
            h.liveManager.applyCheckResult(id, LiveCheckResult.notLive("offline 2"));
            assertNull(s.suppressedVideoId());

            // Now same video id can go live again
            h.liveManager.applyCheckResult(id, LiveCheckResult.live("vid11111111", "Stream 1"));
            assertTrue(s.isLive());
        }
    }

    @Test
    void restoreStateWithAsyncPreviousHookDoesNotApplyStaleLiveFlag() {
        try (TestHarness h = new TestHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Player player = fakePlayer(id, "Charlie", h.sentToPlayer);
            Streamer s = h.store.getOrCreate(id, "Charlie");
            s.setChannelUrl("https://www.youtube.com/@charlie");
            s.setLive(true);
            s.setSource(LiveSource.AUTO);
            s.setStreamUrl("https://www.youtube.com/watch?v=vid22222222");

            CompletableFuture<Void> prevHookFuture = new CompletableFuture<>();
            LiveTagHook prevHook = new LiveTagHook() {
                @Override
                public CompletableFuture<Void> apply(UUID uuid, boolean live) {
                    return prevHookFuture;
                }

                @Override
                public String describe() {
                    return "prev";
                }
            };

            List<Boolean> newHookApplies = new CopyOnWriteArrayList<>();
            h.tagHook = new LiveTagHook() {
                @Override
                public CompletableFuture<Void> apply(UUID uuid, boolean live) {
                    if (uuid.equals(id)) {
                        newHookApplies.add(live);
                    }
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public String describe() {
                    return "new";
                }
            };

            h.liveManager.restoreState(prevHook);

            // Streamer turns off live mode before previousHook async removal finishes
            assertTrue(h.liveManager.stopByCommand(player));
            assertFalse(s.isLive());

            // Complete async previous hook removal and flush main-thread tasks
            prevHookFuture.complete(null);
            h.flushMainTasks();

            assertFalse(newHookApplies.isEmpty());
            assertFalse(newHookApplies.get(newHookApplies.size() - 1),
                    "BUG-07: stale live=true must not overwrite offline state after stopByCommand");
        }
    }

    @Test
    void applyCheckResultHandlesNullWatchUrlSafely() {
        try (TestHarness h = new TestHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Streamer s = h.store.getOrCreate(id, "Dana");
            s.setChannelUrl("https://www.youtube.com/@dana");
            s.setLive(true);
            s.setSource(LiveSource.AUTO);
            s.setStreamUrl("https://www.youtube.com/watch?v=vid33333333");

            assertDoesNotThrow(() -> h.liveManager.applyCheckResult(id, LiveCheckResult.live(null)),
                    "BUG-09: LiveCheckResult.live(null) must not throw NPE when already live");
            assertEquals("https://www.youtube.com/watch?v=vid33333333", s.streamUrl());

            UUID offlineId = UUID.randomUUID();
            Streamer offline = h.store.getOrCreate(offlineId, "Eli");
            offline.setChannelUrl("https://www.youtube.com/@eli");
            assertDoesNotThrow(() -> h.liveManager.applyCheckResult(offlineId, LiveCheckResult.live("")));
            assertFalse(offline.isLive());
        }
    }

    @Test
    void refreshOpenGuisReopensWhenGuiSizeOrTitleChanges() {
        try (TestHarness h = new TestHarness(tempDir.resolve("data.yml"))) {
            FakeOpenGuiView view = new FakeOpenGuiView(54, h.text.render("Old Title"), 2, h.text);
            h.openGuis.add(view);

            // Matching config -> render only
            h.config = testConfig(2, true, "Old Title", 54);
            h.liveManager.refreshOpenGuis();
            assertEquals(1, view.renderCount);
            assertEquals(0, view.reopenCount);

            // Changed title/size -> reopen (not render in-place)
            h.config = testConfig(2, true, "New Title", 27);
            h.liveManager.refreshOpenGuis();
            assertEquals(1, view.reopenCount, "BUG-10: changed gui.size or gui.title must reopen GUI");
            assertEquals(1, view.renderCount);
        }
    }

    @Test
    void goLiveAndEndLiveTrackStreamTitleDiagnosticsAndDiscordWebhooks() {
        try (TestHarness h = new TestHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Player player = fakePlayer(id, "Frank", h.sentToPlayer);
            Streamer s = h.store.getOrCreate(id, "Frank");
            s.setChannelUrl("https://www.youtube.com/@frank");

            h.liveManager.applyCheckResult(id, LiveCheckResult.live("vid44444444", "Hardcore Survival Ep. 1"));

            assertTrue(s.isLive());
            assertEquals("Hardcore Survival Ep. 1", s.streamTitle());
            assertEquals("live", s.lastCheckDetail());
            assertTrue(s.lastCheckedAt() > 0L);
            assertEquals(1, h.discordStartTitles.size());
            assertEquals("Hardcore Survival Ep. 1", h.discordStartTitles.get(0));
            assertEquals("https://www.youtube.com/watch?v=vid44444444", h.discordStartUrls.get(0));

            // Title update while already live updates silently without re-notifying start
            h.liveManager.applyCheckResult(id, LiveCheckResult.live("vid44444444", "Hardcore Survival Ep. 2"));
            assertEquals("Hardcore Survival Ep. 2", s.streamTitle());
            assertEquals(1, h.discordStartTitles.size());

            // End live notifies Discord while streamTitle and streamUrl are still populated, then clears streamTitle
            assertTrue(h.liveManager.stopByCommand(player));
            assertFalse(s.isLive());
            assertNull(s.streamTitle());
            assertNull(s.streamUrl());
            assertEquals(1, h.discordEndTitles.size());
            assertEquals("Hardcore Survival Ep. 2", h.discordEndTitles.get(0));
            assertEquals("https://www.youtube.com/watch?v=vid44444444", h.discordEndUrls.get(0));
        }
    }

    @Test
    void removeStreamerPerformsFullCleanupWhetherLiveOrOffline() {
        try (TestHarness h = new TestHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Player player = fakePlayer(id, "Grace", h.sentToPlayer);
            Streamer s = h.store.getOrCreate(id, "Grace");
            s.setChannelUrl("https://www.youtube.com/@grace");

            FakeOpenGuiView guiView = new FakeOpenGuiView(54, h.text.render("Old Title"), 0, h.text);
            h.openGuis.add(guiView);

            // Start manual live & quit to create both reminder and grace tasks
            assertEquals(LiveManager.ManualResult.STARTED,
                    h.liveManager.startManual(player, "Grace", "https://www.youtube.com/watch?v=vid55555555"));
            h.liveManager.handleQuit(player);
            assertEquals(2, h.createdTasks.size());

            // Record error in poller to ensure backoff exists before removal
            h.poller.pollAll();
            List<Boolean> tagUpdates = new CopyOnWriteArrayList<>();
            h.tagHook = new LiveTagHook() {
                @Override
                public CompletableFuture<Void> apply(UUID uuid, boolean live) {
                    if (uuid.equals(id)) {
                        tagUpdates.add(live);
                    }
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public String describe() {
                    return "spy";
                }
            };

            assertTrue(h.liveManager.removeStreamer(id));
            assertNull(h.store.get(id));
            assertTrue(h.createdTasks.stream().allMatch(AtomicBoolean::get),
                    "Reminder and grace tasks must both be cancelled");
            assertEquals(List.of(false), tagUpdates);
            assertTrue(guiView.renderCount >= 1);
            assertFalse(h.liveManager.removeStreamer(id));
        }
    }

    @Test
    void errorCheckRecordsDiagnosticsAndStreakWithoutChangingLiveState() {
        try (TestHarness h = new TestHarness(tempDir.resolve("data.yml"))) {
            UUID id = UUID.randomUUID();
            Streamer s = h.store.getOrCreate(id, "Hank");
            s.setChannelUrl("https://www.youtube.com/@hank");

            h.liveManager.applyCheckResult(id, LiveCheckResult.error("HTTP 503"));
            assertFalse(s.isLive());
            assertEquals(1, s.errorStreak());
            assertEquals("HTTP 503", s.lastCheckDetail());
            assertTrue(s.lastCheckedAt() > 0L);
        }
    }

    @Test
    void streamSyncCommandResolveTargetUsesOnlyOnlinePlayersAndDataStore() {
        try (TestHarness h = new TestHarness(tempDir.resolve("data.yml"))) {
            UUID onlineId = UUID.randomUUID();
            Player onlinePlayer = fakePlayer(onlineId, "OnlineAlice", h.sentToPlayer);

            UUID storedId = UUID.randomUUID();
            Streamer stored = h.store.getOrCreate(storedId, "OfflineBob");
            stored.setDisplayName("BobTheBuilder");

            StreamSyncCommand.ResolvedTarget fromOnline = StreamSyncCommand.resolveTarget("onlinealice", List.of(onlinePlayer), h.store);
            assertNotNull(fromOnline);
            assertEquals(onlineId, fromOnline.uuid());

            StreamSyncCommand.ResolvedTarget fromStoredName = StreamSyncCommand.resolveTarget("offlinebob", List.of(onlinePlayer), h.store);
            assertNotNull(fromStoredName);
            assertEquals(storedId, fromStoredName.uuid());

            StreamSyncCommand.ResolvedTarget fromDisplayName = StreamSyncCommand.resolveTarget("bobthebuilder", List.of(onlinePlayer), h.store);
            assertNotNull(fromDisplayName);
            assertEquals(storedId, fromDisplayName.uuid());

            StreamSyncCommand.ResolvedTarget fromUuid = StreamSyncCommand.resolveTarget(storedId.toString(), List.of(onlinePlayer), h.store);
            assertNotNull(fromUuid);
            assertEquals(storedId, fromUuid.uuid());

            assertNull(StreamSyncCommand.resolveTarget("UnknownOfflineUser", List.of(onlinePlayer), h.store));
        }
    }

    // ------------------------------------------------------------------ Helpers

    private static PluginConfig testConfig(int offlineConfirmations, boolean discordEnabled, String guiTitle, int guiSize) {
        PluginConfig.Detection detection = new PluginConfig.Detection(
                true, 60, 15, 3, offlineConfirmations,
                "UA", "en-US", "", false, 600, 4_194_304);
        PluginConfig.Announcements announcements = new PluginConfig.Announcements(
                true, List.of("<player> live <url>"), false, null,
                true, 25, List.of("<player> reminder"),
                true, List.of("<player> ended"));
        PluginConfig.ChatLink chatLink = new PluginConfig.ChatLink(
                "[Watch]", "<url>", "[Channel]", "<url>", "<blue>");
        PluginConfig.Gui gui = new PluginConfig.Gui(
                guiTitle, guiSize, Material.GRAY_STAINED_GLASS_PANE,
                "<player>", List.of(), "<player>", List.of(), List.of(),
                "Prev", "Next", "Info", List.of(), "live", "offline");
        PluginConfig.LuckPermsSettings lp = new PluginConfig.LuckPermsSettings(
                false, PluginConfig.LuckPermsSettings.Mode.GROUP, "streamsync_live", true,
                "", 1000, "", 1000, "", 1000, "", 1000);
        PluginConfig.DiscordSettings discord = new PluginConfig.DiscordSettings(
                discordEnabled, "https://discord.com/api/webhooks/123/abc", "StreamSync", "",
                0xFF3B3B, true, true, "<player> live", "<title>\n<url>", "<player> ended", "Uptime <uptime>");
        Map<String, List<String>> messages = Map.of(
                "auto-detected", List.of("auto-detected <url>"),
                "auto-ended", List.of("auto-ended"),
                "welcome-back", List.of("welcome-back")
        );
        return new PluginConfig(
                "[SS] ", " [LIVE]", PluginConfig.TagFormat.LEGACY_AMPERSAND,
                detection, true, 300, 0,
                announcements, chatLink, gui, lp, messages, discord);
    }

    private static Player fakePlayer(UUID uuid, String name, List<Component> messages) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uuid;
                    case "getName" -> name;
                    case "sendMessage" -> {
                        if (args != null && args.length > 0 && args[0] instanceof Component c) {
                            messages.add(c);
                        }
                        yield null;
                    }
                    case "playSound" -> null;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "FakePlayer(" + name + ")";
                    default -> null;
                });
    }

    private static final class FakeOpenGuiView implements PlatformPort.OpenGuiView {
        private final int size;
        private final Component title;
        private final int page;
        private final TextService text;
        int renderCount;
        int reopenCount;
        int closeCount;

        FakeOpenGuiView(int size, Component title, int page, TextService text) {
            this.size = size;
            this.title = title;
            this.page = page;
            this.text = text;
        }

        @Override
        public int page() {
            return page;
        }

        @Override
        public boolean matchesConfig(PluginConfig.Gui cfg) {
            return StreamsGui.configMatches(size, title, cfg, text.render(cfg.title()));
        }

        @Override
        public void render() {
            renderCount++;
        }

        @Override
        public void reopen() {
            reopenCount++;
        }

        @Override
        public void close() {
            closeCount++;
        }
    }

    private static final class TestHarness implements PlatformPort, AutoCloseable {
        final Logger logger = Logger.getLogger("LiveManagerTest");
        final DataStore store;
        final List<Component> broadcasts = new ArrayList<>();
        final List<Component> sentToPlayer = new ArrayList<>();
        final TextService text;
        final Map<UUID, Player> online = new HashMap<>();
        final List<OpenGuiView> openGuis = new ArrayList<>();
        final Queue<Runnable> mainQueue = new ArrayDeque<>();
        final List<AtomicBoolean> createdTasks = new ArrayList<>();
        final List<String> discordStartTitles = new ArrayList<>();
        final List<String> discordStartUrls = new ArrayList<>();
        final List<String> discordEndTitles = new ArrayList<>();
        final List<String> discordEndUrls = new ArrayList<>();

        PluginConfig config = testConfig(2, false, "Old Title", 54);
        LiveTagHook tagHook = new LiveTagHook() {
            @Override
            public CompletableFuture<Void> apply(UUID uuid, boolean live) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public String describe() {
                return "test";
            }
        };
        final LiveManager liveManager;
        final LivePoller poller;

        TestHarness(Path dataFile) {
            this.store = new DataStore(dataFile, logger);
            this.text = new TextService(() -> config, broadcasts::add);
            this.liveManager = new LiveManager(this);
            this.poller = new LivePoller(this, url -> CompletableFuture.completedFuture(LiveCheckResult.notLive("noop")), System::currentTimeMillis);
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
            return tagHook;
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
            return poller;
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
            return online.values();
        }

        @Override
        public Player getPlayer(UUID uuid) {
            return online.get(uuid);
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
            AtomicBoolean cancelled = new AtomicBoolean(false);
            createdTasks.add(cancelled);
            return () -> cancelled.set(true);
        }

        @Override
        public TaskHandle runTaskTimer(Runnable task, long delayTicks, long periodTicks) {
            AtomicBoolean cancelled = new AtomicBoolean(false);
            createdTasks.add(cancelled);
            return () -> cancelled.set(true);
        }

        @Override
        public TaskHandle runTaskTimerAsynchronously(Runnable task, long delayTicks, long periodTicks) {
            return () -> { };
        }

        @Override
        public List<OpenGuiView> openGuis() {
            return openGuis;
        }

        @Override
        public CompletableFuture<Void> notifyDiscordStart(Streamer streamer) {
            discordStartTitles.add(streamer.streamTitle());
            discordStartUrls.add(streamer.currentUrl());
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> notifyDiscordEnd(Streamer streamer) {
            discordEndTitles.add(streamer.streamTitle());
            discordEndUrls.add(streamer.currentUrl());
            return CompletableFuture.completedFuture(null);
        }
    }
}
