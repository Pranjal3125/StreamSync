package dev.streamsync.gui;

import dev.streamsync.config.PluginConfig;
import dev.streamsync.model.Streamer;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamsGuiTest {

    private static PluginConfig.Gui guiConfig(String title, int size) {
        return new PluginConfig.Gui(
                title, size, Material.GRAY_STAINED_GLASS_PANE,
                "<player>", List.of(), "<player>", List.of(), List.of(),
                "Prev", "Next", "Info", List.of(), "", "");
    }

    @Test
    void totalPagesAndClampPageHandleEmptyAndBoundaryInputs() {
        assertEquals(1, StreamsGui.totalPages(0, 45));
        assertEquals(1, StreamsGui.totalPages(1, 45));
        assertEquals(1, StreamsGui.totalPages(45, 45));
        assertEquals(2, StreamsGui.totalPages(46, 45));
        assertEquals(2, StreamsGui.totalPages(90, 45));
        assertEquals(3, StreamsGui.totalPages(91, 45));
        assertEquals(1, StreamsGui.totalPages(10, 0));

        assertEquals(0, StreamsGui.clampPage(-3, 4));
        assertEquals(0, StreamsGui.clampPage(0, 4));
        assertEquals(2, StreamsGui.clampPage(2, 4));
        assertEquals(3, StreamsGui.clampPage(10, 4));
        assertEquals(0, StreamsGui.clampPage(5, 0));
    }

    @Test
    void sortStreamersOrdersLiveFirstThenAlphabeticalCaseInsensitive() {
        Streamer offlineA = new Streamer(UUID.randomUUID());
        offlineA.setDisplayName("alpha");

        Streamer liveZ = new Streamer(UUID.randomUUID());
        liveZ.setDisplayName("Zed");
        liveZ.setLive(true);

        Streamer liveB = new Streamer(UUID.randomUUID());
        liveB.setDisplayName("bob");
        liveB.setLive(true);

        Streamer offlineC = new Streamer(UUID.randomUUID());
        offlineC.setDisplayName("Charlie");

        List<Streamer> sorted = StreamsGui.sortStreamers(List.of(offlineC, liveZ, offlineA, liveB));
        assertEquals(List.of(liveB, liveZ, offlineA, offlineC), sorted);
        assertTrue(StreamsGui.sortStreamers(null).isEmpty());
    }

    @Test
    void configMatchesDetectsSizeAndTitleChanges() {
        PluginConfig.Gui cfg54 = guiConfig("Streamers", 54);
        Component titleA = Component.text("Streamers");
        Component titleB = Component.text("Updated Streamers");

        assertTrue(StreamsGui.configMatches(54, titleA, cfg54, titleA));
        assertFalse(StreamsGui.configMatches(27, titleA, cfg54, titleA));
        assertFalse(StreamsGui.configMatches(54, titleA, cfg54, titleB));
        assertFalse(StreamsGui.configMatches(54, titleA, null, titleA));
    }

    @Test
    void shouldCloseInventoryRequiresMatchingTopHolder() {
        InventoryHolder holderA = new InventoryHolder() {
            @Override
            public Inventory getInventory() {
                return null;
            }
        };
        InventoryHolder holderB = new InventoryHolder() {
            @Override
            public Inventory getInventory() {
                return null;
            }
        };

        assertTrue(StreamsGui.shouldCloseInventory(holderA, holderA));
        assertFalse(StreamsGui.shouldCloseInventory(holderB, holderA));
        assertFalse(StreamsGui.shouldCloseInventory(null, holderA));
        assertFalse(StreamsGui.shouldCloseInventory(holderA, null));
    }

    @Test
    void clickGuardBlocksDuplicateSameTickClicksAndAllowsAfterCooldown() {
        StreamsGui.ClickGuard guard = new StreamsGui.ClickGuard(500L);
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();

        assertTrue(guard.tryAcquire(p1, 1_000L));
        assertFalse(guard.tryAcquire(p1, 1_000L));
        assertFalse(guard.tryAcquire(p1, 1_250L));
        assertTrue(guard.tryAcquire(p2, 1_250L));
        assertEquals(2, guard.trackedCount());

        // Cooldown expired for p1 (1500 - 1000 >= 500)
        assertTrue(guard.tryAcquire(p1, 1_500L));
        // p2 entry (1250) was still active at 1500; at 2000 it gets pruned when p1 acquires
        assertTrue(guard.tryAcquire(p1, 2_000L));
        assertEquals(1, guard.trackedCount());

        guard.release(p1);
        assertTrue(guard.tryAcquire(p1, 2_001L));
        assertFalse(guard.tryAcquire(null, 2_001L));
    }
}
