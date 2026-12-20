package dev.streamsync.hook;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.model.Streamer;
import dev.streamsync.storage.DataStore;
import dev.streamsync.text.TextService;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;

import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * PlaceholderAPI expansion:
 * <ul>
 *     <li>%streamsync_tag%        - formatted [LIVE] tag while live, "" when offline</li>
 *     <li>%streamsync_status%     - LIVE / OFFLINE</li>
 *     <li>%streamsync_url%        - stream URL when live, channel URL when offline ("" if none)</li>
 *     <li>%streamsync_name%       - streamer display name</li>
 *     <li>%streamsync_is_live%    - true / false</li>
 *     <li>%streamsync_live_count% - number of streamers live right now</li>
 *     <li>%streamsync_title%      - current stream title while live, "" when offline</li>
 *     <li>%streamsync_uptime%     - formatted stream uptime while live, "" when offline</li>
 * </ul>
 * Thread-safe (TAB may request placeholders asynchronously). Only loaded when PlaceholderAPI is installed.
 */
public final class StreamSyncExpansion extends PlaceholderExpansion {

    private final Supplier<String> authorSupplier;
    private final Supplier<String> versionSupplier;
    private final Supplier<DataStore> dataStoreSupplier;
    private final Supplier<String> liveTagSupplier;

    public StreamSyncExpansion(StreamSyncPlugin plugin) {
        this(
                () -> String.join(", ", Objects.requireNonNull(plugin, "plugin").getPluginMeta().getAuthors()),
                () -> plugin.getPluginMeta().getVersion(),
                plugin::dataStore,
                () -> plugin.text().tagForPlaceholder());
    }

    public StreamSyncExpansion(
            String author,
            String version,
            Supplier<DataStore> dataStoreSupplier,
            Supplier<String> liveTagSupplier) {
        this(
                () -> author == null ? "" : author,
                () -> version == null ? "" : version,
                dataStoreSupplier,
                liveTagSupplier);
    }

    private StreamSyncExpansion(
            Supplier<String> authorSupplier,
            Supplier<String> versionSupplier,
            Supplier<DataStore> dataStoreSupplier,
            Supplier<String> liveTagSupplier) {
        this.authorSupplier = Objects.requireNonNull(authorSupplier, "authorSupplier");
        this.versionSupplier = Objects.requireNonNull(versionSupplier, "versionSupplier");
        this.dataStoreSupplier = Objects.requireNonNull(dataStoreSupplier, "dataStoreSupplier");
        this.liveTagSupplier = Objects.requireNonNull(liveTagSupplier, "liveTagSupplier");
    }

    /** Registers the expansion and returns an action that unregisters it. */
    public static Runnable registerExpansion(StreamSyncPlugin plugin) {
        StreamSyncExpansion expansion = new StreamSyncExpansion(plugin);
        if (!expansion.register()) {
            throw new IllegalStateException("PlaceholderAPI refused to register the 'streamsync' expansion");
        }
        return expansion::unregister;
    }

    @Override
    public String getIdentifier() {
        return "streamsync";
    }

    @Override
    public String getAuthor() {
        return authorSupplier.get();
    }

    @Override
    public String getVersion() {
        return versionSupplier.get();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public boolean canRegister() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        if (params == null || params.isEmpty()) {
            return null;
        }
        DataStore store = dataStoreSupplier.get();
        String key = params.toLowerCase(Locale.ROOT);
        if (key.equals("live_count")) {
            return String.valueOf(store == null ? 0L : store.liveCount());
        }
        Streamer s = (player == null || store == null) ? null : store.get(player.getUniqueId());
        boolean live = s != null && s.isLive();
        return switch (key) {
            case "tag" -> {
                if (!live) {
                    yield "";
                }
                String tag = liveTagSupplier.get();
                yield tag == null ? "" : tag;
            }
            case "status" -> live ? "LIVE" : "OFFLINE";
            case "is_live" -> String.valueOf(live);
            case "url" -> {
                String url = s == null ? null : s.currentUrl();
                yield url == null ? "" : url;
            }
            case "name" -> s == null
                    ? (player == null || player.getName() == null ? "" : player.getName())
                    : s.displayNameOrName();
            case "title" -> {
                if (!live) {
                    yield "";
                }
                String title = s.streamTitle();
                yield title == null ? "" : title;
            }
            case "uptime" -> (live && s.liveSince() > 0L)
                    ? TextService.formatUptime(s.liveSince(), System.currentTimeMillis())
                    : "";
            default -> null;
        };
    }
}
