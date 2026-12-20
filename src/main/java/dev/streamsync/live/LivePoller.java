package dev.streamsync.live;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.config.PluginConfig;
import dev.streamsync.model.Streamer;
import dev.streamsync.youtube.LiveCheckResult;
import dev.streamsync.youtube.YouTubeUrls;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.logging.Level;

/**
 * Asynchronous polling loop. Runs on a Bukkit async timer; HTTP requests are non-blocking and results are handed
 * back to the main thread for state changes. Overlapping cycles are prevented, concurrency is bounded, and
 * HTTP 429 / repeated errors apply bounded exponential backoff.
 */
public final class LivePoller {

    private record Target(UUID uuid, String name, String liveUrl) {
    }

    private record BackoffState(int errorStreak, long nextAllowedAtMillis) {
    }

    private final PlatformPort port;
    private final Function<String, CompletableFuture<LiveCheckResult>> checkFn;
    private final LongSupplier clockMillis;
    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final Map<UUID, BackoffState> backoffStates = new ConcurrentHashMap<>();
    private final Object cooldownLock = new Object();
    private volatile long globalCooldownUntilMillis;
    private volatile boolean stopped;
    private PlatformPort.TaskHandle task;

    public LivePoller(StreamSyncPlugin plugin) {
        this(new BukkitPlatformPort(plugin));
    }

    public LivePoller(PlatformPort port) {
        this(port, url -> port.checker().check(url), System::currentTimeMillis);
    }

    LivePoller(PlatformPort port, Function<String, CompletableFuture<LiveCheckResult>> checkFn, LongSupplier clockMillis) {
        this.port = Objects.requireNonNull(port, "port");
        this.checkFn = Objects.requireNonNull(checkFn, "checkFn");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    public void start() {
        PluginConfig.Detection d = port.config().detection();
        if (!d.enabled()) {
            port.logger().info("Automatic YouTube live detection is disabled (detection.enabled=false).");
            return;
        }
        long period = d.checkIntervalSeconds() * 20L;
        this.task = port.runTaskTimerAsynchronously(this::pollAll, 100L, period);
    }

    public void stop() {
        stopped = true;
        if (task != null) {
            task.cancel();
            task = null;
        }
    }

    /** Clears any per-target backoff/cooldown state for the given UUID. */
    public void clearBackoff(UUID uuid) {
        if (uuid != null) {
            backoffStates.remove(uuid);
        }
    }

    /** Immediately checks one streamer (e.g. right after /streamsync setchannel or /streamsync admin check). */
    public void checkNow(UUID uuid) {
        if (stopped || uuid == null || !port.config().detection().enabled()) {
            return;
        }
        clearBackoff(uuid);
        Streamer s = port.store().get(uuid);
        if (s == null || s.channelUrl() == null) {
            return;
        }
        Target t = new Target(uuid, s.displayNameOrName(), YouTubeUrls.liveUrl(s.channelUrl()));
        checkFn.apply(t.liveUrl())
                .thenAccept(r -> handleResult(t, r))
                .exceptionally(ex -> {
                    port.logger().log(Level.FINE, "Check failed for " + t.name(), ex);
                    return null;
                });
    }

    void pollAll() {
        if (stopped || !inFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            long now = clockMillis.getAsLong();
            if (now < globalCooldownUntilMillis) {
                inFlight.set(false);
                return;
            }
            List<Target> targets = port.store().all().stream()
                    .filter(s -> s.channelUrl() != null && isTargetEligible(s.uuid(), now))
                    .map(s -> new Target(s.uuid(), s.displayNameOrName(), YouTubeUrls.liveUrl(s.channelUrl())))
                    .toList();
            if (targets.isEmpty()) {
                inFlight.set(false);
                return;
            }
            int lanes = Math.min(port.config().detection().maxConcurrentRequests(), targets.size());
            List<CompletableFuture<Void>> chains = new ArrayList<>(lanes);
            for (int lane = 0; lane < lanes; lane++) {
                CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
                for (int i = lane; i < targets.size(); i += lanes) {
                    Target t = targets.get(i);
                    chain = chain.thenCompose(v -> {
                        if (stopped) {
                            return CompletableFuture.completedFuture(null);
                        }
                        return checkFn.apply(t.liveUrl())
                                .thenAccept(r -> handleResult(t, r))
                                .exceptionally(ex -> {
                                    port.logger().log(Level.FINE, "Check failed for " + t.name(), ex);
                                    return null;
                                });
                    });
                }
                chains.add(chain);
            }
            CompletableFuture.allOf(chains.toArray(CompletableFuture[]::new))
                    .whenComplete((v, ex) -> inFlight.set(false));
        } catch (Throwable t) {
            inFlight.set(false);
            port.logger().log(Level.WARNING, "Polling cycle failed", t);
        }
    }

    private boolean isTargetEligible(UUID uuid, long nowMillis) {
        BackoffState state = backoffStates.get(uuid);
        return state == null || nowMillis >= state.nextAllowedAtMillis();
    }

    private void handleResult(Target target, LiveCheckResult result) {
        if (stopped || !port.isPluginEnabled() || result == null) {
            return;
        }
        updateBackoff(target.uuid(), result);
        dispatch(target, result);
    }

    private void updateBackoff(UUID uuid, LiveCheckResult result) {
        if (result.status() != LiveCheckResult.Status.ERROR) {
            backoffStates.remove(uuid);
            return;
        }
        long now = clockMillis.getAsLong();
        PluginConfig.Detection d = port.config().detection();
        BackoffState updated = backoffStates.compute(uuid, (id, prev) -> {
            int streak = prev == null ? 1 : prev.errorStreak() + 1;
            long expSeconds = computeBackoffSeconds(d.checkIntervalSeconds(), d.maxBackoffSeconds(), streak);
            long retrySeconds = result.retryAfterSeconds() > 0
                    ? Math.min(d.maxBackoffSeconds(), (long) result.retryAfterSeconds())
                    : 0L;
            long effectiveSeconds = Math.max(expSeconds, retrySeconds);
            return new BackoffState(streak, now + effectiveSeconds * 1000L);
        });
        if (result.retryAfterSeconds() > 0) {
            long retryClamped = Math.min(d.maxBackoffSeconds(), (long) result.retryAfterSeconds());
            raiseGlobalCooldown(now + retryClamped * 1000L);
        } else if (result.detail() != null && result.detail().contains("429")) {
            long expSeconds = computeBackoffSeconds(d.checkIntervalSeconds(), d.maxBackoffSeconds(), updated.errorStreak());
            raiseGlobalCooldown(now + expSeconds * 1000L);
        }
    }

    private void raiseGlobalCooldown(long candidateUntilMillis) {
        synchronized (cooldownLock) {
            if (candidateUntilMillis > globalCooldownUntilMillis) {
                globalCooldownUntilMillis = candidateUntilMillis;
            }
        }
    }

    static long computeBackoffSeconds(int baseIntervalSeconds, int maxBackoffSeconds, int streak) {
        long base = Math.max(1L, baseIntervalSeconds);
        long max = Math.max(base, maxBackoffSeconds);
        int shift = Math.max(0, Math.min(20, streak - 1));
        long mult = 1L << shift;
        long delay = base > max / mult ? max : base * mult;
        return Math.min(max, delay);
    }

    long globalCooldownUntilMillis() {
        return globalCooldownUntilMillis;
    }

    long nextAllowedAtMillis(UUID uuid) {
        BackoffState state = backoffStates.get(uuid);
        return state == null ? 0L : state.nextAllowedAtMillis();
    }

    private void dispatch(Target target, LiveCheckResult result) {
        if (stopped || !port.isPluginEnabled()) {
            return;
        }
        if (port.config().detection().debug()) {
            port.logger().info("[debug] " + target.name() + " (" + target.liveUrl() + ") -> "
                    + result.status() + (result.videoId() != null ? " " + result.videoId() : "") + " [" + result.detail() + "]");
        }
        port.runTask(() -> {
            if (stopped || !port.isPluginEnabled()) {
                return;
            }
            port.liveManager().applyCheckResult(target.uuid(), result);
        });
    }
}
