package dev.streamsync;

import dev.streamsync.command.StreamSyncCommand;
import dev.streamsync.command.StreamsCommand;
import dev.streamsync.config.PluginConfig;
import dev.streamsync.gui.GuiListener;
import dev.streamsync.hook.DiscordWebhookNotifier;
import dev.streamsync.hook.LiveTagHook;
import dev.streamsync.hook.LuckPermsTagHook;
import dev.streamsync.hook.NoopTagHook;
import dev.streamsync.hook.StreamSyncExpansion;
import dev.streamsync.listener.PlayerConnectionListener;
import dev.streamsync.live.LiveManager;
import dev.streamsync.live.LivePoller;
import dev.streamsync.storage.DataStore;
import dev.streamsync.text.TextService;
import dev.streamsync.youtube.YouTubeLiveChecker;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Objects;
import java.util.logging.Level;

/**
 * StreamSync main class. Pure Paper + Adventure API (no NMS / CraftBukkit) so the same jar runs on
 * Paper 26.2 and Paper 26.3.
 */
public final class StreamSyncPlugin extends JavaPlugin {

    private PluginConfig pluginConfig;
    private TextService text;
    private DataStore dataStore;
    private LiveTagHook tagHook = NoopTagHook.INSTANCE;
    private YouTubeLiveChecker checker;
    private DiscordWebhookNotifier discordNotifier;
    private LivePoller poller;
    private LiveManager liveManager;
    private Runnable placeholderUnregister;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reloadConfig();
        this.pluginConfig = PluginConfig.load(getConfig(), getLogger());
        this.text = new TextService(this);

        this.dataStore = new DataStore(this);
        this.dataStore.load();

        this.tagHook = createTagHook(pluginConfig);
        this.checker = new YouTubeLiveChecker(this);
        this.discordNotifier = new DiscordWebhookNotifier(this);
        this.liveManager = new LiveManager(this);

        Bukkit.getPluginManager().registerEvents(new PlayerConnectionListener(this), this);
        Bukkit.getPluginManager().registerEvents(new GuiListener(), this);

        StreamSyncCommand streamSyncCommand = new StreamSyncCommand(this);
        PluginCommand streamSync = Objects.requireNonNull(
                getCommand("streamsync"), "command 'streamsync' missing from plugin.yml");
        streamSync.setExecutor(streamSyncCommand);
        streamSync.setTabCompleter(streamSyncCommand);
        PluginCommand streams = Objects.requireNonNull(
                getCommand("streams"), "command 'streams' missing from plugin.yml");
        streams.setExecutor(new StreamsCommand(this));

        liveManager.restoreState(null);

        this.poller = new LivePoller(this);
        poller.start();

        if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            try {
                this.placeholderUnregister = StreamSyncExpansion.registerExpansion(this);
                getLogger().info("Hooked into PlaceholderAPI (%streamsync_tag%, %streamsync_status%, %streamsync_url%, ...).");
            } catch (Throwable t) {
                getLogger().log(Level.WARNING, "Failed to register PlaceholderAPI expansion", t);
            }
        }

        getLogger().info("StreamSync enabled - " + dataStore.all().size() + " streamer(s) loaded, "
                + "tag hook: " + tagHook.describe() + ".");
    }

    @Override
    public void onDisable() {
        if (poller != null) {
            poller.stop();
        }
        if (liveManager != null) {
            liveManager.closeAllGuis();
            liveManager.cancelAllTasks();
        }
        if (placeholderUnregister != null) {
            try {
                placeholderUnregister.run();
            } catch (Throwable ignored) {
                // PlaceholderAPI may already be disabled
            }
            placeholderUnregister = null;
        }
        if (checker != null) {
            checker.close();
        }
        if (discordNotifier != null) {
            discordNotifier.close();
        }
        if (dataStore != null) {
            dataStore.shutdown();
        }
        tagHook = NoopTagHook.INSTANCE;
    }

    /**
     * Reloads config.yml and data.yml without duplicating timers. Must be called on the main thread.
     */
    public void reloadAll() {
        poller.stop();
        liveManager.cancelAllTasks();
        dataStore.awaitPendingWrites();

        PluginConfig oldConfig = this.pluginConfig;
        reloadConfig();
        this.pluginConfig = PluginConfig.load(getConfig(), getLogger());

        LiveTagHook previousHook = null;
        if (!Objects.equals(oldConfig.luckPerms(), pluginConfig.luckPerms())) {
            previousHook = this.tagHook;
            this.tagHook = createTagHook(pluginConfig);
        }

        dataStore.load();
        liveManager.restoreState(previousHook);
        liveManager.refreshOpenGuis();

        this.poller = new LivePoller(this);
        poller.start();
        getLogger().info("StreamSync reloaded: " + dataStore.all().size() + " streamer(s), tag hook: " + tagHook.describe() + ".");
    }

    private LiveTagHook createTagHook(PluginConfig config) {
        if (!config.luckPerms().enabled()) {
            return NoopTagHook.INSTANCE;
        }
        if (!Bukkit.getPluginManager().isPluginEnabled("LuckPerms")) {
            getLogger().info("LuckPerms not found - LuckPerms tag integration disabled (PlaceholderAPI/TAB still works).");
            return NoopTagHook.INSTANCE;
        }
        try {
            return LuckPermsTagHook.create(this, config.luckPerms());
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Failed to hook into LuckPerms", t);
            return NoopTagHook.INSTANCE;
        }
    }

    public PluginConfig pluginConfig() {
        return pluginConfig;
    }

    public TextService text() {
        return text;
    }

    public DataStore dataStore() {
        return dataStore;
    }

    public LiveTagHook tagHook() {
        return tagHook;
    }

    public YouTubeLiveChecker checker() {
        return checker;
    }

    public DiscordWebhookNotifier discordNotifier() {
        return discordNotifier;
    }

    public LivePoller poller() {
        return poller;
    }

    public LiveManager liveManager() {
        return liveManager;
    }
}
