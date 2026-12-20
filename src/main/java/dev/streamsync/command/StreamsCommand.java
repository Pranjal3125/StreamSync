package dev.streamsync.command;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.gui.StreamsGui;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** /streams - opens the StreamSync streamer GUI (requires streamsync.use). */
public final class StreamsCommand implements CommandExecutor {

    private static final String PERM_USE = "streamsync.use";

    private final StreamSyncPlugin plugin;

    public StreamsCommand(StreamSyncPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            plugin.text().send(sender, "players-only");
            return true;
        }
        if (!player.hasPermission(PERM_USE)) {
            plugin.text().send(player, "no-permission");
            return true;
        }
        new StreamsGui(plugin).open(player);
        return true;
    }
}
