package dev.streamsync.live;

import dev.streamsync.config.PluginConfig;
import dev.streamsync.hook.DiscordWebhookNotifier;
import dev.streamsync.hook.LiveTagHook;
import dev.streamsync.model.Streamer;
import dev.streamsync.storage.DataStore;
import dev.streamsync.text.TextService;
import dev.streamsync.youtube.YouTubeLiveChecker;
import net.kyori.adventure.sound.Sound;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

/**
 * Abstraction over Paper/Bukkit server interactions and plugin services so {@link LiveManager}
 * and {@link LivePoller} can be unit-tested deterministically without a live Paper server.
 */
public interface PlatformPort {

    interface TaskHandle {
        void cancel();
    }

    interface OpenGuiView {
        int page();

        boolean matchesConfig(PluginConfig.Gui cfg);

        void render();

        void reopen();

        void close();
    }

    PluginConfig config();

    DataStore store();

    TextService text();

    LiveTagHook tagHook();

    YouTubeLiveChecker checker();

    DiscordWebhookNotifier discordNotifier();

    LiveManager liveManager();

    LivePoller poller();

    Logger logger();

    boolean isPluginEnabled();

    Collection<? extends Player> onlinePlayers();

    Player getPlayer(UUID uuid);

    void playSoundToOnline(Sound sound);

    TaskHandle runTask(Runnable task);

    TaskHandle runTaskLater(Runnable task, long delayTicks);

    TaskHandle runTaskTimer(Runnable task, long delayTicks, long periodTicks);

    TaskHandle runTaskTimerAsynchronously(Runnable task, long delayTicks, long periodTicks);

    List<OpenGuiView> openGuis();

    default CompletableFuture<Void> notifyDiscordStart(Streamer streamer) {
        DiscordWebhookNotifier notifier = discordNotifier();
        return notifier != null ? notifier.notifyStart(streamer) : CompletableFuture.completedFuture(null);
    }

    default CompletableFuture<Void> notifyDiscordEnd(Streamer streamer) {
        DiscordWebhookNotifier notifier = discordNotifier();
        return notifier != null ? notifier.notifyEnd(streamer) : CompletableFuture.completedFuture(null);
    }
}
