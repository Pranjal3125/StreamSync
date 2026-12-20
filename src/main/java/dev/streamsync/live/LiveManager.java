package dev.streamsync.live;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.config.PluginConfig;
import dev.streamsync.hook.LiveTagHook;
import dev.streamsync.model.LiveSource;
import dev.streamsync.model.Streamer;
import dev.streamsync.storage.DataStore;
import dev.streamsync.youtube.LiveCheckResult;
import dev.streamsync.youtube.YouTubeUrls;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Central live-state machine. All methods must be called on the main server thread.
 * <ul>
 *     <li>OFFLINE -> LIVE triggers exactly one start announcement and one reminder timer per UUID.</li>
 *     <li>Already-live updates (reconnects, consecutive polls, manual re-runs) never re-announce.</li>
 *     <li>AUTO streams ignore Minecraft disconnects entirely; MANUAL streams use a quit grace period.</li>
 * </ul>
 */
public final class LiveManager {

    public enum ManualResult { STARTED, UPDATED, NO_URL }

    private enum EndReason { COMMAND, STREAM_ENDED, GRACE_EXPIRED }

    private final PlatformPort port;
    private final Map<UUID, PlatformPort.TaskHandle> reminderTasks = new HashMap<>();
    private final Map<UUID, PlatformPort.TaskHandle> graceTasks = new HashMap<>();

    public LiveManager(StreamSyncPlugin plugin) {
        this(new BukkitPlatformPort(plugin));
    }

    public LiveManager(PlatformPort port) {
        this.port = Objects.requireNonNull(port, "port");
    }

    private PluginConfig cfg() {
        return port.config();
    }

    private DataStore store() {
        return port.store();
    }

    // ------------------------------------------------------------------ startup / reload

    /**
     * Re-creates runtime state from data.yml after enable/reload: reminder timers for live streamers (no start
     * broadcast), grace countdowns for manual streamers who are not online, and LuckPerms tag sync.
     *
     * @param previousHook if the LuckPerms settings changed on reload, the old hook (its tags are removed first)
     */
    public void restoreState(LiveTagHook previousHook) {
        LiveTagHook hook = port.tagHook();
        for (Streamer s : store().all()) {
            UUID id = s.uuid();
            boolean live = s.isLive();
            if (previousHook != null && previousHook != hook) {
                previousHook.apply(id, false).whenComplete((v, ex) -> port.runTask(() -> {
                    Streamer current = store().get(id);
                    hook.apply(id, current != null && current.isLive());
                }));
            } else {
                hook.apply(id, live);
            }
            if (live) {
                startReminder(s);
                if (s.source() == LiveSource.MANUAL && cfg().autoOffOnQuitManual() && port.getPlayer(id) == null) {
                    beginQuitGrace(s);
                }
            }
        }
    }

    // ------------------------------------------------------------------ manual mode

    public ManualResult startManual(Player player, String displayName, String explicitUrl) {
        UUID id = player.getUniqueId();
        Streamer existing = store().get(id);
        String url = explicitUrl;
        if (url == null && existing != null) {
            if (existing.isLive() && existing.streamUrl() != null) {
                url = existing.streamUrl();
            } else if (existing.channelUrl() != null) {
                url = YouTubeUrls.liveUrl(existing.channelUrl());
            }
        }
        if (url == null) {
            return ManualResult.NO_URL;
        }
        Streamer s = existing != null ? existing : store().getOrCreate(id, player.getName());
        s.setDisplayName(displayName);
        s.setLastKnownName(player.getName());
        cancelGrace(id);

        if (s.isLive()) {
            // Already live: update info silently - never re-announce.
            if (explicitUrl != null) {
                s.setStreamUrl(explicitUrl);
            }
            store().saveAsync();
            port.tagHook().apply(id, true);
            refreshOpenGuis();
            return ManualResult.UPDATED;
        }
        s.clearSuppression();
        goLive(s, LiveSource.MANUAL, url, null);
        return ManualResult.STARTED;
    }

    /** /streamsync off. Returns false if the player was not live. */
    public boolean stopByCommand(Player player) {
        return player != null && stopByCommand(player.getUniqueId());
    }

    /** Turns off live mode for a UUID (player /streamsync off or /streamsync admin off). */
    public boolean stopByCommand(UUID id) {
        Streamer s = store().get(id);
        if (s == null || !s.isLive()) {
            return false;
        }
        if (s.channelUrl() != null) {
            String videoId = YouTubeUrls.extractVideoId(s.streamUrl());
            int cooldown = cfg().offSuppressCooldownMinutes();
            s.setSuppressedVideoId(videoId != null ? videoId : "*");
            s.setSuppressedUntil(cooldown > 0 ? System.currentTimeMillis() + cooldown * 60_000L : 0L);
        }
        endLive(s, EndReason.COMMAND);
        return true;
    }

    /**
     * Removes a streamer completely whether live or offline: cancels timers, removes LuckPerms live tags,
     * clears poller backoff state, removes from DataStore, saves async, and refreshes open GUIs.
     */
    public boolean removeStreamer(UUID id) {
        if (id == null) {
            return false;
        }
        cancelReminder(id);
        cancelGrace(id);
        port.tagHook().apply(id, false);
        LivePoller poller = port.poller();
        if (poller != null) {
            poller.clearBackoff(id);
        }
        boolean removed = store().remove(id);
        if (removed) {
            store().saveAsync();
            refreshOpenGuis();
            port.logger().info("Removed streamer " + id + " from DataStore.");
        }
        return removed;
    }

    // ------------------------------------------------------------------ automatic detection

    public void applyCheckResult(UUID id, LiveCheckResult result) {
        Streamer s = store().get(id);
        if (s == null || s.channelUrl() == null || result == null) {
            return;
        }
        s.setLastCheckedAt(System.currentTimeMillis());
        s.setLastCheckDetail(result.detail());

        switch (result.status()) {
            case ERROR -> {
                int streak = s.incrementErrorStreak();
                if (cfg().detection().debug()) {
                    port.logger().info("[debug] check failed for " + s.displayNameOrName() + ": " + result.detail());
                } else if (streak == 5 || streak % 30 == 0) {
                    port.logger().warning("Could not check " + s.channelUrl() + " " + streak + " times in a row ("
                            + result.detail() + "). Live state is kept unchanged until checks succeed again.");
                }
            }
            case NOT_LIVE -> {
                s.resetErrorStreak();
                int required = cfg().detection().offlineConfirmations();
                boolean suppressionChanged = false;
                if (s.isLive() && s.source() == LiveSource.AUTO) {
                    int strikes = s.incrementOfflineStrikes();
                    if (strikes >= required) {
                        s.clearSuppression();
                        endLive(s, EndReason.STREAM_ENDED);
                        return;
                    }
                } else if (s.suppressedVideoId() != null || s.suppressedUntil() != 0L) {
                    int strikes = s.incrementOfflineStrikes();
                    if (strikes >= required) {
                        suppressionChanged = s.clearSuppression();
                        s.resetOfflineStrikes();
                    }
                } else {
                    s.resetOfflineStrikes();
                }
                if (suppressionChanged) {
                    store().saveAsync();
                }
            }
            case LIVE -> {
                s.resetErrorStreak();
                s.resetOfflineStrikes();
                String videoId = result.videoId();
                String url = result.watchUrl();
                if (videoId == null || videoId.isBlank() || url == null) {
                    s.setLastCheckDetail("invalid live result: missing videoId");
                    return;
                }
                if (isSuppressed(s, videoId)) {
                    return;
                }
                String title = normalizeTitle(result.title());
                if (s.isLive()) {
                    boolean changed = false;
                    if (s.source() == LiveSource.MANUAL) {
                        // YouTube confirms the stream: hand over to auto mode (disconnects no longer matter).
                        s.setSource(LiveSource.AUTO);
                        cancelGrace(id);
                        changed = true;
                    }
                    if (!Objects.equals(url, s.streamUrl())) {
                        s.setStreamUrl(url);
                        changed = true;
                    }
                    if (title != null && !Objects.equals(title, s.streamTitle())) {
                        s.setStreamTitle(title);
                        changed = true;
                    }
                    if (changed) {
                        store().saveAsync();
                        refreshOpenGuis();
                    }
                    return;
                }
                goLive(s, LiveSource.AUTO, url, title);
                Player online = port.getPlayer(id);
                if (online != null) {
                    port.text().send(online, "auto-detected",
                            port.text().streamerResolver(s.displayNameOrName(), url, true, s.streamTitle(), s.liveSince()));
                }
            }
        }
    }

    private boolean isSuppressed(Streamer s, String videoId) {
        String suppressed = s.suppressedVideoId();
        if (suppressed == null) {
            return false;
        }
        long until = s.suppressedUntil();
        if (until > 0 && System.currentTimeMillis() >= until) {
            s.clearSuppression();
            store().saveAsync();
            return false;
        }
        if (suppressed.equals("*") || suppressed.equals(videoId)) {
            return true;
        }
        // A different broadcast started -> it is a new stream.
        s.clearSuppression();
        store().saveAsync();
        return false;
    }

    // ------------------------------------------------------------------ join / quit

    public void handleJoin(Player player) {
        Streamer s = store().get(player.getUniqueId());
        if (s == null) {
            return;
        }
        if (!player.getName().equals(s.lastKnownName())) {
            s.setLastKnownName(player.getName());
            store().saveAsync();
        }
        boolean wasInGrace = cancelGrace(player.getUniqueId());
        port.tagHook().apply(player.getUniqueId(), s.isLive());
        if (s.isLive() && wasInGrace) {
            port.text().send(player, "welcome-back");
        }
    }

    public void handleQuit(Player player) {
        Streamer s = store().get(player.getUniqueId());
        if (s == null || !s.isLive()) {
            return;
        }
        // AUTO streams: ignore disconnects completely - YouTube's state is the source of truth.
        if (s.source() == LiveSource.MANUAL && cfg().autoOffOnQuitManual()) {
            beginQuitGrace(s);
        }
    }

    private void beginQuitGrace(Streamer s) {
        UUID id = s.uuid();
        cancelGrace(id);
        int seconds = cfg().manualGraceSeconds();
        if (seconds <= 0) {
            endLive(s, EndReason.GRACE_EXPIRED);
            return;
        }
        PlatformPort.TaskHandle task = port.runTaskLater(() -> {
            graceTasks.remove(id);
            Streamer current = store().get(id);
            if (current != null && current.isLive() && current.source() == LiveSource.MANUAL && port.getPlayer(id) == null) {
                endLive(current, EndReason.GRACE_EXPIRED);
            }
        }, seconds * 20L);
        graceTasks.put(id, task);
        port.logger().info(s.displayNameOrName() + " left while in manual live mode - keeping live status for "
                + seconds + "s in case they reconnect.");
    }

    private boolean cancelGrace(UUID id) {
        PlatformPort.TaskHandle task = graceTasks.remove(id);
        if (task != null) {
            task.cancel();
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ transitions

    private void goLive(Streamer s, LiveSource source, String url, String title) {
        UUID id = s.uuid();
        s.setLive(true);
        s.setSource(source);
        s.setStreamUrl(url);
        s.setStreamTitle(normalizeTitle(title));
        s.setLiveSince(System.currentTimeMillis());
        s.resetOfflineStrikes();
        s.clearSuppression();
        store().saveAsync();

        port.tagHook().apply(id, true);
        PluginConfig.Announcements a = cfg().announcements();
        if (a.startEnabled()) {
            port.text().broadcast(a.startMessage(),
                    port.text().streamerResolver(s.displayNameOrName(), url, true, s.streamTitle(), s.liveSince()));
            if (a.soundEnabled() && a.sound() != null) {
                port.playSoundToOnline(a.sound());
            }
        }
        port.notifyDiscordStart(s);
        startReminder(s);
        refreshOpenGuis();
        port.logger().info(s.displayNameOrName() + " is now LIVE (" + source.name().toLowerCase(Locale.ROOT) + "): " + url);
    }

    private void endLive(Streamer s, EndReason reason) {
        UUID id = s.uuid();
        cancelReminder(id);
        cancelGrace(id);

        String previousTitle = s.streamTitle();
        long previousLiveSince = s.liveSince();
        port.notifyDiscordEnd(s);

        s.setLive(false);
        s.setSource(LiveSource.NONE);
        s.setStreamUrl(null);
        s.setStreamTitle(null);
        s.setLiveSince(0L);
        s.resetOfflineStrikes();
        store().saveAsync();

        port.tagHook().apply(id, false);
        PluginConfig.Announcements a = cfg().announcements();
        if (a.endEnabled()) {
            port.text().broadcast(a.endMessage(),
                    port.text().streamerResolver(s.displayNameOrName(), s.channelUrl(), false, previousTitle, previousLiveSince));
        }
        Player online = port.getPlayer(id);
        if (online != null && reason == EndReason.STREAM_ENDED) {
            port.text().send(online, "auto-ended");
        }
        refreshOpenGuis();
        port.logger().info(s.displayNameOrName() + " is no longer live (" + reason.name().toLowerCase(Locale.ROOT) + ").");
    }

    // ------------------------------------------------------------------ reminders

    private void startReminder(Streamer s) {
        UUID id = s.uuid();
        cancelReminder(id); // never spawn duplicates
        PluginConfig.Announcements a = cfg().announcements();
        if (!a.reminderEnabled()) {
            return;
        }
        long period = a.reminderPeriodTicks();
        PlatformPort.TaskHandle task = port.runTaskTimer(() -> {
            Streamer current = store().get(id);
            if (current == null || !current.isLive()) {
                cancelReminder(id);
                return;
            }
            String url = current.streamUrl() != null ? current.streamUrl() : current.channelUrl();
            TagResolver resolver = port.text().streamerResolver(
                    current.displayNameOrName(), url, true, current.streamTitle(), current.liveSince());
            port.text().broadcast(cfg().announcements().reminderMessage(), resolver);
        }, period, period);
        reminderTasks.put(id, task);
    }

    private void cancelReminder(UUID id) {
        PlatformPort.TaskHandle task = reminderTasks.remove(id);
        if (task != null) {
            task.cancel();
        }
    }

    /** Cancels every reminder and grace task (disable / reload). */
    public void cancelAllTasks() {
        reminderTasks.values().forEach(PlatformPort.TaskHandle::cancel);
        reminderTasks.clear();
        graceTasks.values().forEach(PlatformPort.TaskHandle::cancel);
        graceTasks.clear();
    }

    // ------------------------------------------------------------------ GUI helpers

    public void refreshOpenGuis() {
        PluginConfig.Gui guiCfg = cfg().gui();
        for (PlatformPort.OpenGuiView view : port.openGuis()) {
            if (!view.matchesConfig(guiCfg)) {
                view.reopen();
            } else {
                view.render();
            }
        }
    }

    /** Closes all open streamer GUIs (used on disable so items can never be taken). */
    public void closeAllGuis() {
        for (PlatformPort.OpenGuiView view : port.openGuis()) {
            view.close();
        }
    }

    private static String normalizeTitle(String title) {
        return title == null || title.isBlank() ? null : title;
    }
}
