package dev.streamsync.text;

import dev.streamsync.config.PluginConfig;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TextServiceTest {

    private static PluginConfig configWithFormat(PluginConfig.TagFormat format) {
        return new PluginConfig(
                "<gray>[SS]</gray> ",
                "<#FF3B3B>[LIVE]</#FF3B3B>",
                format,
                new PluginConfig.Detection(true, 60, 15, 3, 2, "UA", "en-US", "", false),
                true, 300, 0,
                new PluginConfig.Announcements(true, List.of(), false, null, false, 25, List.of(), false, List.of()),
                new PluginConfig.ChatLink("<red>[Watch]</red>", "<gray>Watch <player></gray>",
                        "<red>[Channel]</red>", "<gray>Channel <player></gray>", "<aqua>"),
                new PluginConfig.Gui("StreamSync", 54, Material.GRAY_STAINED_GLASS_PANE,
                        "<player>", List.of(), "<player>", List.of(), List.of(),
                        "Prev", "Next", "Info", List.of(), "", ""),
                new PluginConfig.LuckPermsSettings(false, PluginConfig.LuckPermsSettings.Mode.GROUP,
                        "streamsync_live", true, "", 1000, "", 1000, "", 1000, "", 1000),
                Map.of());
    }

    @Test
    void formatUptimeFormatsSecondsMinutesAndHours() {
        long base = 1_000_000_000L;
        assertEquals("0s", TextService.formatUptime(0L, base));
        assertEquals("0s", TextService.formatUptime(base + 1000L, base));
        assertEquals("45s", TextService.formatUptime(base, base + 45_000L));
        assertEquals("12m", TextService.formatUptime(base, base + 12 * 60_000L));
        assertEquals("1h 23m", TextService.formatUptime(base, base + (60 + 23) * 60_000L));
        assertEquals("2h", TextService.formatUptime(base, base + 2 * 3_600_000L));
    }

    @Test
    void stripFormattingRemovesMiniMessageTagsAndHandlesNull() {
        assertEquals("", TextService.stripFormatting(null));
        assertEquals("", TextService.stripFormatting(""));
        assertEquals("LIVE on YouTube", TextService.stripFormatting("<#FF3B3B><bold>LIVE</bold></#FF3B3B> on YouTube"));
        assertEquals("Line1\nLine2", TextService.stripFormatting("<green>Line1</green><newline><gray>Line2</gray>"));
    }

    @Test
    void streamerResolverPreventsMiniMessageInjectionInTitleAndPlayerName() {
        TextService service = new TextService(() -> configWithFormat(PluginConfig.TagFormat.LEGACY_AMPERSAND), c -> { });
        String maliciousTitle = "<red>Injected</red><click:run_command:/op evil>Evil</click>";
        String maliciousName = "<gold>FakeAdmin</gold>";
        long liveSince = System.currentTimeMillis() - 65_000L;

        TagResolver resolver = service.streamerResolver(
                maliciousName, "https://www.youtube.com/watch?v=dQw4w9WgXcQ", true, maliciousTitle, liveSince);
        Component rendered = service.render("<player> | <title> | <uptime> | <link>", resolver);

        String plain = PlainTextComponentSerializer.plainText().serialize(rendered);
        assertTrue(plain.contains(maliciousName));
        assertTrue(plain.contains(maliciousTitle));
        assertTrue(plain.contains("1m"));
        assertNull(rendered.clickEvent());
        // No child component may carry the injected run_command click event
        assertTrue(hasNoRunCommand(rendered));
    }

    @Test
    void plainResolverIncludesTitleAndUptimeSafely() {
        TextService service = new TextService(() -> configWithFormat(PluginConfig.TagFormat.PLAIN), c -> { });
        String rawTitle = "<bold>My Stream</bold>";
        TagResolver resolver = service.plainResolver(
                "Alice", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", rawTitle, System.currentTimeMillis() - 30_000L);

        Component item = service.item("<white><player>: <title> (<uptime>)</white>", resolver);
        String plain = PlainTextComponentSerializer.plainText().serialize(item);
        assertTrue(plain.startsWith("Alice: <bold>My Stream</bold> ("));
    }

    @Test
    void broadcastAndTagForPlaceholderWorkWithoutBukkit() {
        AtomicReference<PluginConfig> cfg = new AtomicReference<>(configWithFormat(PluginConfig.TagFormat.LEGACY_AMPERSAND));
        List<Component> sent = new ArrayList<>();
        TextService service = new TextService(cfg::get, sent::add);

        service.broadcast(List.of("<prefix>Hello <player>"), service.plainResolver("Bob", null));
        assertEquals(1, sent.size());
        assertEquals("[SS] Hello Bob", PlainTextComponentSerializer.plainText().serialize(sent.get(0)));

        assertEquals("&#ff3b3b[LIVE]", service.tagForPlaceholder());

        cfg.set(configWithFormat(PluginConfig.TagFormat.PLAIN));
        assertEquals("[LIVE]", service.tagForPlaceholder());

        cfg.set(configWithFormat(PluginConfig.TagFormat.MINIMESSAGE));
        assertEquals("<#FF3B3B>[LIVE]</#FF3B3B>", service.tagForPlaceholder());
    }

    private static boolean hasNoRunCommand(Component component) {
        ClickEvent click = component.clickEvent();
        if (click != null && click.action() == ClickEvent.Action.RUN_COMMAND) {
            return false;
        }
        for (Component child : component.children()) {
            if (!hasNoRunCommand(child)) {
                return false;
            }
        }
        return true;
    }
}
