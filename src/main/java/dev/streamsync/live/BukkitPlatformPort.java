package dev.streamsync.live;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.config.PluginConfig;
import dev.streamsync.gui.StreamsGui;
import dev.streamsync.hook.DiscordWebhookNotifier;
import dev.streamsync.hook.LiveTagHook;
import dev.streamsync.storage.DataStore;
import dev.streamsync.text.TextService;
import dev.streamsync.youtube.YouTubeLiveChecker;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Production {@link PlatformPort} backed by {@link StreamSyncPlugin} and {@link Bukkit}.
 */
public final class BukkitPlatformPort implements PlatformPort {

    private static final TaskHandle NOOP_TASK = () -> { };

    private final StreamSyncPlugin plugin;

    public BukkitPlatformPort(StreamSyncPlugin plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
    }

    @Override
    public PluginConfig config() {
        return plugin.pluginConfig();
    }

    @Override
    public DataStore store() {
        return plugin.dataStore();
    }

    @Override
    public TextService text() {
        return plugin.text();
    }

    @Override
    public LiveTagHook tagHook() {
        return plugin.tagHook();
    }

    @Override
    public YouTubeLiveChecker checker() {
        return plugin.checker();
    }

    @Override
    public DiscordWebhookNotifier discordNotifier() {
        return plugin.discordNotifier();
    }

    @Override
    public LiveManager liveManager() {
        return plugin.liveManager();
    }

    @Override
    public LivePoller poller() {
        return plugin.poller();
    }

    @Override
    public Logger logger() {
        return plugin.getLogger();
    }

    @Override
    public boolean isPluginEnabled() {
        return plugin.isEnabled();
    }

    @Override
    public Collection<? extends Player> onlinePlayers() {
        return Bukkit.getOnlinePlayers();
    }

    @Override
    public Player getPlayer(UUID uuid) {
        return Bukkit.getPlayer(uuid);
    }

    @Override
    public void playSoundToOnline(Sound sound) {
        if (sound == null) {
            return;
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.playSound(sound);
        }
    }

    @Override
    public TaskHandle runTask(Runnable task) {
        try {
            BukkitTask bukkitTask = Bukkit.getScheduler().runTask(plugin, task);
            return bukkitTask::cancel;
        } catch (IllegalPluginAccessException ignored) {
            return NOOP_TASK;
        }
    }

    @Override
    public TaskHandle runTaskLater(Runnable task, long delayTicks) {
        try {
            BukkitTask bukkitTask = Bukkit.getScheduler().runTaskLater(plugin, task, delayTicks);
            return bukkitTask::cancel;
        } catch (IllegalPluginAccessException ignored) {
            return NOOP_TASK;
        }
    }

    @Override
    public TaskHandle runTaskTimer(Runnable task, long delayTicks, long periodTicks) {
        try {
            BukkitTask bukkitTask = Bukkit.getScheduler().runTaskTimer(plugin, task, delayTicks, periodTicks);
            return bukkitTask::cancel;
        } catch (IllegalPluginAccessException ignored) {
            return NOOP_TASK;
        }
    }

    @Override
    public TaskHandle runTaskTimerAsynchronously(Runnable task, long delayTicks, long periodTicks) {
        try {
            BukkitTask bukkitTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, task, delayTicks, periodTicks);
            return bukkitTask::cancel;
        } catch (IllegalPluginAccessException ignored) {
            return NOOP_TASK;
        }
    }

    @Override
    public List<OpenGuiView> openGuis() {
        List<OpenGuiView> views = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            InventoryHolder holder = p.getOpenInventory().getTopInventory().getHolder(false);
            if (holder instanceof StreamsGui gui) {
                views.add(new BukkitOpenGuiView(plugin, p, gui));
            }
        }
        return views;
    }

    private record BukkitOpenGuiView(StreamSyncPlugin plugin, Player player, StreamsGui gui) implements OpenGuiView {
        @Override
        public int page() {
            return gui.page();
        }

        @Override
        public boolean matchesConfig(PluginConfig.Gui cfg) {
            return gui.matchesConfig(cfg);
        }

        @Override
        public void render() {
            gui.render();
        }

        @Override
        public void reopen() {
            StreamsGui reopened = new StreamsGui(plugin);
            reopened.setPage(gui.page());
            reopened.render();
            reopened.open(player);
        }

        @Override
        public void close() {
            player.closeInventory();
        }
    }
}
