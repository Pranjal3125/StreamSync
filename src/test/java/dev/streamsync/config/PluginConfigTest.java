package dev.streamsync.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginConfigTest {

    @Test
    void loadsBundledConfigYmlWithStreamSyncDefaultsAndBounds() {
        YamlConfiguration yaml;
        try (var in = Objects.requireNonNull(
                getClass().getClassLoader().getResourceAsStream("config.yml"), "config.yml resource")) {
            yaml = YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        PluginConfig cfg = PluginConfig.load(yaml, Logger.getLogger("PluginConfigTest"));
        assertNotNull(cfg);
        assertEquals(PluginConfig.DEFAULT_PREFIX, cfg.prefix());
        assertEquals(PluginConfig.DEFAULT_GUI_TITLE, cfg.gui().title());
        assertEquals(PluginConfig.DEFAULT_LUCKPERMS_GROUP, cfg.luckPerms().group());
        assertEquals(600, cfg.detection().maxBackoffSeconds());
        assertEquals(4_194_304, cfg.detection().maxBodyBytes());
        assertFalse(cfg.discord().enabled());
        assertEquals("StreamSync", cfg.discord().username());
        assertEquals(0xFF3B3B, cfg.discord().embedColor());
        assertTrue(cfg.discord().announceStart());
        assertFalse(cfg.discord().announceEnd());
    }

    @Test
    void loadsLegacyConfigWithoutNewKeysAndClampsOutOfRangeValues() throws Exception {
        YamlConfiguration legacy = new YamlConfiguration();
        legacy.loadFromString("""
                prefix: "[SS] "
                tag:
                  text: " [LIVE]"
                  placeholder-format: LEGACY_AMPERSAND
                check-interval-seconds: 60
                detection:
                  enabled: true
                  request-timeout-seconds: 15
                  max-concurrent-requests: 3
                  offline-confirmations: 2
                  max-backoff-seconds: 99999
                  max-body-bytes: 100
                gui:
                  title: "Streamers"
                  size: 54
                  filler-material: GRAY_STAINED_GLASS_PANE
                luckperms:
                  enabled: false
                  mode: group
                  group: ""
                """);

        PluginConfig cfg = PluginConfig.load(legacy, Logger.getLogger("PluginConfigTest"));
        assertEquals(3600, cfg.detection().maxBackoffSeconds());
        assertEquals(65_536, cfg.detection().maxBodyBytes());
        assertEquals(PluginConfig.DEFAULT_LUCKPERMS_GROUP, cfg.luckPerms().group());
        assertFalse(cfg.discord().enabled());
        assertEquals("StreamSync", cfg.discord().username());
        assertEquals(0xFF3B3B, cfg.discord().embedColor());
        assertTrue(cfg.discord().announceStart());
        assertFalse(cfg.discord().announceEnd());
    }

    @Test
    void missingPrefixAndGuiTitleFallBackToStreamSyncDefaults() {
        YamlConfiguration empty = new YamlConfiguration();
        PluginConfig cfg = PluginConfig.load(empty, Logger.getLogger("PluginConfigTest"));
        assertEquals(PluginConfig.DEFAULT_PREFIX, cfg.prefix());
        assertEquals(PluginConfig.DEFAULT_GUI_TITLE, cfg.gui().title());
        assertEquals(PluginConfig.DEFAULT_LUCKPERMS_GROUP, cfg.luckPerms().group());
        assertEquals("StreamSync", cfg.discord().username());
    }
}
