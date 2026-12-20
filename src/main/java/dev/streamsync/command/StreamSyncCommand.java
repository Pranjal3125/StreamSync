package dev.streamsync.command;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.gui.StreamsGui;
import dev.streamsync.live.LiveManager;
import dev.streamsync.model.LiveSource;
import dev.streamsync.model.Streamer;
import dev.streamsync.storage.DataStore;
import dev.streamsync.text.TextService;
import dev.streamsync.youtube.YouTubeUrls;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * /streamsync setchannel &lt;url|@handle&gt; | /streamsync &lt;display_name&gt; [stream_url] | /streamsync off
 * | /streamsync gui | /streamsync status [player] | /streamsync admin &lt;setchannel|off|remove|check&gt; ... | /streamsync reload
 */
public final class StreamSyncCommand implements TabExecutor {

    private static final String PERM_USE = "streamsync.use";
    private static final String PERM_ADMIN = "streamsync.admin";
    private static final int MAX_NAME_LENGTH = 32;
    private static final Set<String> RESERVED_SUBCOMMANDS = Set.of(
            "setchannel", "off", "gui", "reload", "help", "status", "admin"
    );

    public record ResolvedTarget(UUID uuid, String name) {
    }

    private final StreamSyncPlugin plugin;

    public StreamSyncCommand(StreamSyncPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sendHelp(sender);
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "help" -> sendHelp(sender);
            case "gui" -> openGui(sender);
            case "reload" -> reload(sender);
            case "setchannel" -> setChannel(sender, args);
            case "off" -> off(sender);
            case "status" -> status(sender, args);
            case "admin" -> admin(sender, args);
            default -> manualLive(sender, args);
        }
        return true;
    }

    private void sendHelp(CommandSender sender) {
        plugin.text().send(sender, "help");
        if (sender.hasPermission(PERM_USE)) {
            sender.sendMessage(plugin.text().render(
                    "<gray>/streamsync status</gray> <dark_gray>-</dark_gray> <white>view your live status & check details</white>"));
        }
        if (sender.hasPermission(PERM_ADMIN)) {
            sender.sendMessage(plugin.text().render(
                    "<gray><cmd></gray> <dark_gray>-</dark_gray> <white>inspect a streamer (admin)</white>",
                    Placeholder.unparsed("cmd", "/streamsync status <player>")));
            sender.sendMessage(plugin.text().render(
                    "<gray><cmd></gray> <dark_gray>-</dark_gray> <white>manage streamers (admin)</white>",
                    Placeholder.unparsed("cmd", "/streamsync admin <setchannel|off|remove|check> ...")));
        }
    }

    private void openGui(CommandSender sender) {
        Player player = requireUser(sender);
        if (player == null) {
            return;
        }
        new StreamsGui(plugin).open(player);
    }

    private void reload(CommandSender sender) {
        if (!sender.hasPermission(PERM_ADMIN)) {
            plugin.text().send(sender, "no-permission");
            return;
        }
        plugin.reloadAll();
        plugin.text().send(sender, "reloaded");
    }

    private void setChannel(CommandSender sender, String[] args) {
        Player player = requireUser(sender);
        if (player == null) {
            return;
        }
        if (args.length < 2) {
            plugin.text().send(player, "setchannel-usage");
            return;
        }
        Optional<String> channel = YouTubeUrls.parseChannel(String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
        if (channel.isEmpty()) {
            plugin.text().send(player, "invalid-channel");
            return;
        }
        Streamer s = plugin.dataStore().getOrCreate(player.getUniqueId(), player.getName());
        s.setLastKnownName(player.getName());
        s.setChannelUrl(channel.get());
        s.clearSuppression();
        s.resetOfflineStrikes();
        plugin.dataStore().saveAsync();
        plugin.text().send(player, "channel-set",
                plugin.text().streamerResolver(s.displayNameOrName(), channel.get(), false));
        plugin.liveManager().refreshOpenGuis();
        plugin.poller().checkNow(player.getUniqueId());
    }

    private void off(CommandSender sender) {
        Player player = requireUser(sender);
        if (player == null) {
            return;
        }
        if (plugin.liveManager().stopByCommand(player)) {
            plugin.text().send(player, "live-off");
        } else {
            plugin.text().send(player, "not-live");
        }
    }

    private void status(CommandSender sender, String[] args) {
        ResolvedTarget target;
        if (args.length <= 1) {
            Player player = requireUser(sender);
            if (player == null) {
                return;
            }
            target = new ResolvedTarget(player.getUniqueId(), player.getName());
        } else {
            if (!sender.hasPermission(PERM_ADMIN)) {
                plugin.text().send(sender, "no-permission");
                return;
            }
            target = resolveTarget(args[1]);
            if (target == null) {
                sendTargetNotFound(sender, args[1]);
                return;
            }
        }

        Streamer s = plugin.dataStore().get(target.uuid());
        String displayName = s != null ? s.displayNameOrName() : target.name();
        String channel = (s != null && s.channelUrl() != null) ? s.channelUrl() : "none";

        sender.sendMessage(plugin.text().render(
                "<prefix><white>Status for <gold><player></gold>:</white>",
                Placeholder.unparsed("player", displayName)));
        sender.sendMessage(plugin.text().render(
                "<gray>Channel:</gray> <white><channel></white>",
                Placeholder.unparsed("channel", channel)));

        if (s != null && s.isLive()) {
            String mode = s.source() == LiveSource.AUTO ? "LIVE (auto)" : "LIVE (manual)";
            String streamUrl = s.streamUrl() != null ? s.streamUrl() : channel;
            String uptime = s.liveSince() > 0L
                    ? TextService.formatUptime(s.liveSince(), System.currentTimeMillis())
                    : "0s";
            sender.sendMessage(plugin.text().render(
                    "<gray>State:</gray> <red><bold><mode></bold></red> <dark_gray>|</dark_gray> <gray>Uptime:</gray> <white><uptime></white>",
                    Placeholder.unparsed("mode", mode),
                    Placeholder.unparsed("uptime", uptime)));
            sender.sendMessage(plugin.text().render(
                    "<gray>Stream:</gray> <white><url></white>",
                    Placeholder.unparsed("url", streamUrl)));
            if (s.streamTitle() != null && !s.streamTitle().isBlank()) {
                sender.sendMessage(plugin.text().render(
                        "<gray>Title:</gray> <white><title></white>",
                        Placeholder.unparsed("title", s.streamTitle())));
            }
        } else {
            sender.sendMessage(plugin.text().render("<gray>State:</gray> <dark_gray>OFFLINE</dark_gray>"));
            if (s != null && s.suppressedVideoId() != null) {
                String untilText = s.suppressedUntil() > 0L
                        ? " (cooldown active)"
                        : " (until broadcast ends)";
                sender.sendMessage(plugin.text().render(
                        "<gray>Suppressed:</gray> <yellow><video></yellow><gray><note></gray>",
                        Placeholder.unparsed("video", s.suppressedVideoId()),
                        Placeholder.unparsed("note", untilText)));
            }
        }

        if (s != null && s.lastCheckedAt() > 0L) {
            String age = TextService.formatUptime(s.lastCheckedAt(), System.currentTimeMillis()) + " ago";
            String detail = s.lastCheckDetail() != null ? s.lastCheckDetail() : "ok";
            String streakInfo = s.errorStreak() > 0 ? " (error streak: " + s.errorStreak() + ")" : "";
            sender.sendMessage(plugin.text().render(
                    "<gray>Last check:</gray> <white><age></white> <dark_gray>-</dark_gray> <gray><detail><streak></gray>",
                    Placeholder.unparsed("age", age),
                    Placeholder.unparsed("detail", detail),
                    Placeholder.unparsed("streak", streakInfo)));
        } else {
            sender.sendMessage(plugin.text().render("<gray>Last check:</gray> <dark_gray>not checked yet</dark_gray>"));
        }
    }

    private void admin(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERM_ADMIN)) {
            plugin.text().send(sender, "no-permission");
            return;
        }
        if (args.length < 2) {
            sendAdminUsage(sender);
            return;
        }
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "setchannel" -> adminSetChannel(sender, args);
            case "off" -> adminOff(sender, args);
            case "remove" -> adminRemove(sender, args);
            case "check" -> adminCheck(sender, args);
            default -> sendAdminUsage(sender);
        }
    }

    private void sendAdminUsage(CommandSender sender) {
        sender.sendMessage(plugin.text().render(
                "<prefix><red>Usage: <usage></red>",
                Placeholder.unparsed("usage",
                        "/streamsync admin <setchannel <player> <url|@handle> | off <player> | remove <player> | check [player]>")));
    }

    private void adminSetChannel(CommandSender sender, String[] args) {
        if (args.length < 4) {
            sender.sendMessage(plugin.text().render(
                    "<prefix><red>Usage: <usage></red>",
                    Placeholder.unparsed("usage", "/streamsync admin setchannel <player> <url|@handle>")));
            return;
        }
        ResolvedTarget target = resolveTarget(args[2]);
        if (target == null) {
            sendTargetNotFound(sender, args[2]);
            return;
        }
        Optional<String> channel = YouTubeUrls.parseChannel(String.join(" ", Arrays.copyOfRange(args, 3, args.length)));
        if (channel.isEmpty()) {
            plugin.text().send(sender, "invalid-channel");
            return;
        }
        Streamer s = plugin.dataStore().getOrCreate(target.uuid(), target.name());
        if (target.name() != null && !target.name().isBlank()) {
            s.setLastKnownName(target.name());
        }
        s.setChannelUrl(channel.get());
        s.clearSuppression();
        s.resetOfflineStrikes();
        plugin.dataStore().saveAsync();
        plugin.liveManager().refreshOpenGuis();
        plugin.poller().checkNow(target.uuid());
        sender.sendMessage(plugin.text().render(
                "<prefix><green>Linked <white><player></white>'s channel to</green> <white><channel></white>",
                Placeholder.unparsed("player", s.displayNameOrName()),
                Placeholder.unparsed("channel", channel.get())));
    }

    private void adminOff(CommandSender sender, String[] args) {
        if (args.length < 3) {
            sender.sendMessage(plugin.text().render(
                    "<prefix><red>Usage: <usage></red>",
                    Placeholder.unparsed("usage", "/streamsync admin off <player>")));
            return;
        }
        ResolvedTarget target = resolveTarget(args[2]);
        if (target == null) {
            sendTargetNotFound(sender, args[2]);
            return;
        }
        if (plugin.liveManager().stopByCommand(target.uuid())) {
            sender.sendMessage(plugin.text().render(
                    "<prefix><yellow>Turned off live mode for <white><player></white>.</yellow>",
                    Placeholder.unparsed("player", target.name())));
        } else {
            sender.sendMessage(plugin.text().render(
                    "<prefix><red><player> is not live right now.</red>",
                    Placeholder.unparsed("player", target.name())));
        }
    }

    private void adminRemove(CommandSender sender, String[] args) {
        if (args.length < 3) {
            sender.sendMessage(plugin.text().render(
                    "<prefix><red>Usage: <usage></red>",
                    Placeholder.unparsed("usage", "/streamsync admin remove <player>")));
            return;
        }
        ResolvedTarget target = resolveTarget(args[2]);
        if (target == null) {
            sendTargetNotFound(sender, args[2]);
            return;
        }
        if (plugin.liveManager().removeStreamer(target.uuid())) {
            sender.sendMessage(plugin.text().render(
                    "<prefix><yellow>Removed <white><player></white> from StreamSync.</yellow>",
                    Placeholder.unparsed("player", target.name())));
        } else {
            sender.sendMessage(plugin.text().render(
                    "<prefix><red><player> has no StreamSync entry to remove.</red>",
                    Placeholder.unparsed("player", target.name())));
        }
    }

    private void adminCheck(CommandSender sender, String[] args) {
        if (args.length < 3) {
            int checked = 0;
            for (Streamer s : plugin.dataStore().all()) {
                if (s.channelUrl() != null) {
                    plugin.poller().checkNow(s.uuid());
                    checked++;
                }
            }
            sender.sendMessage(plugin.text().render(
                    "<prefix><green>Triggered immediate live check for <white><count></white> channel(s).</green>",
                    Placeholder.unparsed("count", String.valueOf(checked))));
            return;
        }
        ResolvedTarget target = resolveTarget(args[2]);
        if (target == null) {
            sendTargetNotFound(sender, args[2]);
            return;
        }
        Streamer s = plugin.dataStore().get(target.uuid());
        if (s == null || s.channelUrl() == null) {
            plugin.text().send(sender, "no-channel", Placeholder.unparsed("player", target.name()));
            return;
        }
        plugin.poller().checkNow(target.uuid());
        sender.sendMessage(plugin.text().render(
                "<prefix><green>Checking <white><player></white>'s channel now...</green>",
                Placeholder.unparsed("player", s.displayNameOrName())));
    }

    private void sendTargetNotFound(CommandSender sender, String query) {
        sender.sendMessage(plugin.text().render(
                "<prefix><red>Player '<white><player></white>' was not found (must be online or registered in StreamSync).</red>",
                Placeholder.unparsed("player", query)));
    }

    private ResolvedTarget resolveTarget(String query) {
        Player exact = Bukkit.getPlayerExact(query);
        if (exact != null) {
            return new ResolvedTarget(exact.getUniqueId(), exact.getName());
        }
        return resolveTarget(query, Bukkit.getOnlinePlayers(), plugin.dataStore());
    }

    /**
     * Resolves a target strictly from online players and {@link DataStore} (lastKnownName, displayName, or UUID).
     * Never calls {@code Bukkit.getOfflinePlayer(String)}.
     */
    public static ResolvedTarget resolveTarget(String query, Collection<? extends Player> onlinePlayers, DataStore store) {
        if (query == null || query.isBlank()) {
            return null;
        }
        String trimmed = query.trim();
        if (onlinePlayers != null) {
            for (Player p : onlinePlayers) {
                if (p.getName().equalsIgnoreCase(trimmed)) {
                    return new ResolvedTarget(p.getUniqueId(), p.getName());
                }
            }
        }
        if (store != null) {
            for (Streamer s : store.all()) {
                if (s.lastKnownName() != null && s.lastKnownName().equalsIgnoreCase(trimmed)) {
                    return new ResolvedTarget(s.uuid(), s.lastKnownName());
                }
            }
            for (Streamer s : store.all()) {
                if (s.displayName() != null && s.displayName().equalsIgnoreCase(trimmed)) {
                    return new ResolvedTarget(s.uuid(), s.displayNameOrName());
                }
            }
        }
        try {
            UUID parsed = UUID.fromString(trimmed);
            if (onlinePlayers != null) {
                for (Player p : onlinePlayers) {
                    if (p.getUniqueId().equals(parsed)) {
                        return new ResolvedTarget(p.getUniqueId(), p.getName());
                    }
                }
            }
            if (store != null) {
                Streamer byId = store.get(parsed);
                if (byId != null) {
                    return new ResolvedTarget(byId.uuid(), byId.displayNameOrName());
                }
            }
        } catch (IllegalArgumentException ignored) {
            // Not a UUID
        }
        return null;
    }

    private void manualLive(CommandSender sender, String[] args) {
        Player player = requireUser(sender);
        if (player == null) {
            return;
        }
        String explicitUrl = null;
        int nameEnd = args.length;
        String last = args[args.length - 1];
        if (YouTubeUrls.looksLikeUrl(last)) {
            Optional<String> normalized = YouTubeUrls.normalizeStreamUrl(last);
            if (normalized.isEmpty()) {
                plugin.text().send(player, "invalid-url");
                return;
            }
            explicitUrl = normalized.get();
            nameEnd--;
        }
        String displayName = String.join(" ", Arrays.copyOfRange(args, 0, nameEnd)).trim();
        if (displayName.isEmpty()) {
            displayName = player.getName();
        }
        if (displayName.length() > MAX_NAME_LENGTH) {
            plugin.text().send(player, "name-too-long");
            return;
        }
        LiveManager.ManualResult result = plugin.liveManager().startManual(player, displayName, explicitUrl);
        switch (result) {
            case NO_URL -> plugin.text().send(player, "no-url");
            case UPDATED -> plugin.text().send(player, "live-updated");
            case STARTED -> {
                Streamer s = plugin.dataStore().get(player.getUniqueId());
                String url = s == null ? null : s.streamUrl();
                plugin.text().send(player, "live-started", plugin.text().streamerResolver(displayName, url, true));
            }
        }
    }

    /** Returns the player if the sender is a player with streamsync.use, otherwise sends an error and returns null. */
    private Player requireUser(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            plugin.text().send(sender, "players-only");
            return null;
        }
        if (!player.hasPermission(PERM_USE)) {
            plugin.text().send(player, "no-permission");
            return null;
        }
        return player;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            options.add("help");
            if (sender.hasPermission(PERM_USE)) {
                options.add("gui");
                options.add("setchannel");
                options.add("off");
                options.add("status");
                if (sender instanceof Player p) {
                    options.add(p.getName());
                }
            }
            if (sender.hasPermission(PERM_ADMIN)) {
                options.add("admin");
                options.add("reload");
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("setchannel") && sender.hasPermission(PERM_USE)) {
            options.add("@");
            options.add("https://www.youtube.com/@");
            options.add("https://www.youtube.com/channel/");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("status") && sender.hasPermission(PERM_ADMIN)) {
            options.addAll(knownTargetNames());
        } else if (args.length == 2 && args[0].equalsIgnoreCase("admin") && sender.hasPermission(PERM_ADMIN)) {
            options.add("setchannel");
            options.add("off");
            options.add("remove");
            options.add("check");
        } else if (args.length == 3 && args[0].equalsIgnoreCase("admin") && sender.hasPermission(PERM_ADMIN)) {
            String sub = args[1].toLowerCase(Locale.ROOT);
            if (sub.equals("setchannel") || sub.equals("off") || sub.equals("remove") || sub.equals("check")) {
                options.addAll(knownTargetNames());
            }
        } else if (args.length >= 4 && args[0].equalsIgnoreCase("admin")
                && args[1].equalsIgnoreCase("setchannel") && sender.hasPermission(PERM_ADMIN)) {
            options.add("@");
            options.add("https://www.youtube.com/@");
            options.add("https://www.youtube.com/channel/");
        } else if (args.length >= 2 && sender.hasPermission(PERM_USE)
                && !RESERVED_SUBCOMMANDS.contains(args[0].toLowerCase(Locale.ROOT))) {
            options.add("https://www.youtube.com/watch?v=");
            options.add("https://youtu.be/");
        }
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        return options.stream().filter(o -> o.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }

    private List<String> knownTargetNames() {
        Set<String> names = new LinkedHashSet<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            names.add(p.getName());
        }
        for (Streamer s : plugin.dataStore().all()) {
            if (s.lastKnownName() != null && !s.lastKnownName().isBlank()) {
                names.add(s.lastKnownName());
            }
        }
        return List.copyOf(names);
    }
}
