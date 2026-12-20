package dev.streamsync.gui;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.config.PluginConfig;
import dev.streamsync.model.Streamer;
import dev.streamsync.text.TextService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Paginated streamer GUI. The holder identifies our inventory; all clicks/drags are cancelled in {@link GuiListener}.
 * Layout: all rows except the last show player heads; the bottom row holds navigation and info.
 */
public final class StreamsGui implements InventoryHolder {

    private static final Comparator<Streamer> ORDER = Comparator
            .comparing((Streamer s) -> !s.isLive())
            .thenComparing(s -> s.displayNameOrName().toLowerCase(Locale.ROOT))
            .thenComparing(Streamer::uuid);

    private static final long CLICK_COOLDOWN_MILLIS = 500L;

    private final StreamSyncPlugin plugin;
    private final Inventory inventory;
    private final int size;
    private final Component renderedTitle;
    private final int contentSlots;
    private final int prevSlot;
    private final int infoSlot;
    private final int nextSlot;
    private final Map<Integer, UUID> slotTargets = new HashMap<>();
    private final ClickGuard clickGuard = new ClickGuard(CLICK_COOLDOWN_MILLIS);
    private int page;
    private int pages = 1;

    public StreamsGui(StreamSyncPlugin plugin) {
        this.plugin = plugin;
        PluginConfig.Gui cfg = plugin.pluginConfig().gui();
        this.size = cfg.size();
        this.renderedTitle = plugin.text().render(cfg.title());
        this.contentSlots = size - 9;
        this.prevSlot = size - 9 + 3;
        this.infoSlot = size - 9 + 4;
        this.nextSlot = size - 9 + 5;
        this.inventory = Bukkit.createInventory(this, size, renderedTitle);
        render();
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    public void open(Player player) {
        player.openInventory(inventory);
    }

    public int page() {
        return page;
    }

    public void setPage(int page) {
        this.page = clampPage(page, pages);
    }

    public boolean matchesConfig(PluginConfig.Gui cfg) {
        if (cfg == null) {
            return false;
        }
        return configMatches(size, renderedTitle, cfg, plugin.text().render(cfg.title()));
    }

    /** (Re)draws the current page. */
    public void render() {
        PluginConfig.Gui cfg = plugin.pluginConfig().gui();
        TextService text = plugin.text();
        List<Streamer> streamers = sortStreamers(plugin.dataStore().all());
        long liveCount = streamers.stream().filter(Streamer::isLive).count();

        pages = totalPages(streamers.size(), contentSlots);
        page = clampPage(page, pages);

        slotTargets.clear();
        ItemStack filler = filler(cfg.fillerMaterial());
        for (int i = 0; i < size; i++) {
            inventory.setItem(i, filler);
        }

        int start = page * contentSlots;
        for (int i = 0; i < contentSlots && start + i < streamers.size(); i++) {
            Streamer s = streamers.get(start + i);
            inventory.setItem(i, head(s, cfg, text));
            slotTargets.put(i, s.uuid());
        }

        if (page > 0) {
            inventory.setItem(prevSlot, named(Material.ARROW, text, cfg.previousPage(), List.of()));
        }
        if (page < pages - 1) {
            inventory.setItem(nextSlot, named(Material.ARROW, text, cfg.nextPage(), List.of()));
        }
        TagResolver info = TagResolver.resolver(
                Placeholder.unparsed("live", String.valueOf(liveCount)),
                Placeholder.unparsed("total", String.valueOf(streamers.size())),
                Placeholder.unparsed("page", String.valueOf(page + 1)),
                Placeholder.unparsed("pages", String.valueOf(pages)));
        inventory.setItem(infoSlot, named(Material.BOOK, text, cfg.infoName(), cfg.infoLore(), info));
    }

    /** Handles a click on a raw slot of this (top) inventory. */
    public void handleClick(Player player, int rawSlot) {
        if (rawSlot == prevSlot && page > 0) {
            page--;
            render();
            return;
        }
        if (rawSlot == nextSlot && page < pages - 1) {
            page++;
            render();
            return;
        }
        UUID target = slotTargets.get(rawSlot);
        if (target == null) {
            return;
        }
        if (!clickGuard.tryAcquire(player.getUniqueId(), System.currentTimeMillis())) {
            return;
        }
        Streamer s = plugin.dataStore().get(target);
        if (s == null) {
            return;
        }
        // Close on the next tick only if the player is still viewing this GUI.
        Bukkit.getScheduler().runTask(plugin, () -> {
            InventoryHolder currentHolder = player.getOpenInventory().getTopInventory().getHolder(false);
            if (shouldCloseInventory(currentHolder, this)) {
                player.closeInventory();
            }
        });

        PluginConfig.Gui cfg = plugin.pluginConfig().gui();
        TextService text = plugin.text();
        String name = s.displayNameOrName();
        if (s.isLive() && s.streamUrl() != null) {
            player.sendMessage(text.render(cfg.clickMessageLive(),
                    text.streamerResolver(name, s.streamUrl(), true, s.streamTitle(), s.liveSince())));
        } else if (s.channelUrl() != null) {
            player.sendMessage(text.render(cfg.clickMessageOffline(),
                    text.streamerResolver(name, s.channelUrl(), false, null, 0L)));
        } else {
            text.send(player, "no-channel", Placeholder.unparsed("player", name));
        }
    }

    private ItemStack head(Streamer s, PluginConfig.Gui cfg, TextService text) {
        boolean live = s.isLive();
        boolean hasChannel = s.channelUrl() != null;
        TagResolver resolver = text.plainResolver(
                s.displayNameOrName(),
                s.currentUrl(),
                live ? s.streamTitle() : null,
                live ? s.liveSince() : 0L);
        List<String> lore = live ? cfg.liveLore() : (hasChannel ? cfg.offlineLore() : cfg.noChannelLore());

        ItemStack item = ItemStack.of(Material.PLAYER_HEAD);
        item.editMeta(SkullMeta.class, meta -> {
            meta.setOwningPlayer(Bukkit.getOfflinePlayer(s.uuid()));
            meta.displayName(text.item(live ? cfg.liveName() : cfg.offlineName(), resolver));
            meta.lore(text.itemLines(lore, resolver));
            if (live) {
                meta.setEnchantmentGlintOverride(true);
            }
        });
        return item;
    }

    private static ItemStack filler(Material material) {
        ItemStack item = ItemStack.of(material);
        item.editMeta(meta -> meta.setHideTooltip(true));
        return item;
    }

    private static ItemStack named(Material material, TextService text, String name, List<String> lore, TagResolver... resolvers) {
        ItemStack item = ItemStack.of(material);
        item.editMeta(meta -> {
            meta.displayName(text.item(name, resolvers));
            if (!lore.isEmpty()) {
                meta.lore(text.itemLines(lore, resolvers));
            }
        });
        return item;
    }

    // ------------------------------------------------------------------ pure testable helpers

    public static int totalPages(int totalStreamers, int contentSlots) {
        if (totalStreamers <= 0 || contentSlots <= 0) {
            return 1;
        }
        return Math.max(1, (totalStreamers + contentSlots - 1) / contentSlots);
    }

    public static int clampPage(int page, int pages) {
        int safePages = Math.max(1, pages);
        return Math.max(0, Math.min(page, safePages - 1));
    }

    public static List<Streamer> sortStreamers(Collection<Streamer> streamers) {
        if (streamers == null || streamers.isEmpty()) {
            return List.of();
        }
        return streamers.stream().sorted(ORDER).toList();
    }

    public static boolean configMatches(int currentSize, Component currentTitle,
                                        PluginConfig.Gui cfg, Component renderedCfgTitle) {
        if (cfg == null) {
            return false;
        }
        return currentSize == cfg.size() && Objects.equals(currentTitle, renderedCfgTitle);
    }

    public static boolean shouldCloseInventory(InventoryHolder topHolder, InventoryHolder expectedHolder) {
        return expectedHolder != null && topHolder == expectedHolder;
    }

    public static final class ClickGuard {
        private final long cooldownMillis;
        private final Map<UUID, Long> lastClickAt = new HashMap<>();

        public ClickGuard(long cooldownMillis) {
            this.cooldownMillis = Math.max(0L, cooldownMillis);
        }

        public synchronized boolean tryAcquire(UUID playerId, long nowMillis) {
            if (playerId == null) {
                return false;
            }
            if (cooldownMillis > 0L) {
                lastClickAt.entrySet().removeIf(entry -> nowMillis - entry.getValue() >= cooldownMillis);
            }
            Long previous = lastClickAt.get(playerId);
            if (previous != null && (nowMillis - previous) < cooldownMillis) {
                return false;
            }
            lastClickAt.put(playerId, nowMillis);
            return true;
        }

        public synchronized void release(UUID playerId) {
            if (playerId != null) {
                lastClickAt.remove(playerId);
            }
        }

        public synchronized int trackedCount() {
            return lastClickAt.size();
        }
    }
}
