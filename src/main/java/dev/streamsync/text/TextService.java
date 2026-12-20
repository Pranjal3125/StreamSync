package dev.streamsync.text;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.config.PluginConfig;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * All MiniMessage / Adventure rendering. User-controlled values (display names, URLs, stream titles)
 * are always inserted with {@link Placeholder#unparsed} or {@link Tag#inserting(Component)},
 * so players can never inject MiniMessage tags.
 */
public final class TextService {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final LegacyComponentSerializer LEGACY_AMPERSAND = LegacyComponentSerializer.builder()
            .character('&').hexColors().build();
    private static final LegacyComponentSerializer LEGACY_SECTION = LegacyComponentSerializer.builder()
            .character(LegacyComponentSerializer.SECTION_CHAR).hexColors().useUnusualXRepeatedCharacterHexFormat().build();

    private record CachedTag(PluginConfig config, String value) {
    }

    private final Supplier<PluginConfig> configSupplier;
    private final Consumer<Component> broadcaster;
    private volatile CachedTag cachedTag;

    public TextService(StreamSyncPlugin plugin) {
        this(Objects.requireNonNull(plugin, "plugin")::pluginConfig,
                component -> Bukkit.getServer().sendMessage(component));
    }

    public TextService(Supplier<PluginConfig> configSupplier, Consumer<Component> broadcaster) {
        this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
        this.broadcaster = Objects.requireNonNull(broadcaster, "broadcaster");
    }

    private PluginConfig cfg() {
        return configSupplier.get();
    }

    /** Global placeholders: &lt;prefix&gt; and &lt;tag&gt;. */
    public TagResolver base() {
        PluginConfig c = cfg();
        return TagResolver.resolver(
                Placeholder.parsed("prefix", c.prefix()),
                Placeholder.parsed("tag", c.tagText()));
    }

    public Component render(String template, TagResolver... extra) {
        if (template == null || template.isEmpty()) {
            return Component.empty();
        }
        return MM.deserialize(template, TagResolver.resolver(base(), TagResolver.resolver(extra)));
    }

    /** Renders text for item names/lore (italic disabled unless explicitly set). */
    public Component item(String template, TagResolver... extra) {
        return render(template, extra).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }

    public List<Component> itemLines(List<String> templates, TagResolver... extra) {
        List<Component> out = new ArrayList<>(templates.size());
        for (String line : templates) {
            out.add(item(line, extra));
        }
        return out;
    }

    /** Sends a configured message (all lines) from the messages section. */
    public void send(Audience audience, String key, TagResolver... extra) {
        for (String line : cfg().message(key)) {
            audience.sendMessage(render(line, extra));
        }
    }

    /** Broadcasts lines to every online player and the console (or configured test broadcaster). */
    public void broadcast(List<String> lines, TagResolver... extra) {
        for (String line : lines) {
            broadcaster.accept(render(line, extra));
        }
    }

    /**
     * Placeholders for a streamer: &lt;player&gt; (plain text), &lt;url&gt; (clickable URL text) and &lt;link&gt;
     * (clickable button built with ClickEvent.openUrl + HoverEvent.showText).
     */
    public TagResolver streamerResolver(String displayName, String url, boolean live) {
        return streamerResolver(displayName, url, live, null, 0L);
    }

    /**
     * Placeholders for a streamer including &lt;title&gt; (unparsed) and &lt;uptime&gt; (formatted duration).
     */
    public TagResolver streamerResolver(String displayName, String url, boolean live, String title, long liveSince) {
        String safeName = displayName == null ? "" : displayName;
        String safeUrl = url == null ? "" : url;
        String safeTitle = title == null ? "" : title;
        String uptime = liveSince > 0L ? formatUptime(liveSince, System.currentTimeMillis()) : "";
        return TagResolver.resolver(
                Placeholder.unparsed("player", safeName),
                Placeholder.component("url", urlComponent(safeName, safeUrl, live, safeTitle, liveSince)),
                Placeholder.component("link", link(safeName, safeUrl, live, safeTitle, liveSince)),
                TagResolver.resolver("title", Tag.inserting(Component.text(safeTitle))),
                Placeholder.unparsed("uptime", uptime));
    }

    /** Plain placeholders for item names/lore (no click events, which do nothing in items). */
    public TagResolver plainResolver(String displayName, String url) {
        return plainResolver(displayName, url, null, 0L);
    }

    /** Plain placeholders including &lt;title&gt; (unparsed) and &lt;uptime&gt;. */
    public TagResolver plainResolver(String displayName, String url, String title, long liveSince) {
        String safeName = displayName == null ? "" : displayName;
        String safeUrl = url == null ? "" : url;
        String safeTitle = title == null ? "" : title;
        String uptime = liveSince > 0L ? formatUptime(liveSince, System.currentTimeMillis()) : "";
        return TagResolver.resolver(
                Placeholder.unparsed("player", safeName),
                Placeholder.unparsed("url", safeUrl),
                TagResolver.resolver("title", Tag.inserting(Component.text(safeTitle))),
                Placeholder.unparsed("uptime", uptime));
    }

    /** The clickable [▶ Watch Live] / [▶ Visit Channel] button. */
    public Component link(String displayName, String url, boolean live) {
        return link(displayName, url, live, null, 0L);
    }

    private Component link(String displayName, String url, boolean live, String title, long liveSince) {
        if (url == null || url.isBlank()) {
            return Component.empty();
        }
        PluginConfig.ChatLink cl = cfg().chatLink();
        Component label = render(live ? cl.liveText() : cl.channelText(),
                plainResolver(displayName, url, title, liveSince));
        return label
                .clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(hover(displayName, url, live, title, liveSince)));
    }

    /** The URL itself as clickable text. */
    public Component urlComponent(String displayName, String url, boolean live) {
        return urlComponent(displayName, url, live, null, 0L);
    }

    private Component urlComponent(String displayName, String url, boolean live, String title, long liveSince) {
        if (url == null || url.isBlank()) {
            return Component.empty();
        }
        Component text = MM.deserialize(cfg().chatLink().urlStyle() + "<raw_url>", Placeholder.unparsed("raw_url", url));
        return text
                .clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(hover(displayName, url, live, title, liveSince)));
    }

    private Component hover(String displayName, String url, boolean live, String title, long liveSince) {
        PluginConfig.ChatLink cl = cfg().chatLink();
        return render(live ? cl.liveHover() : cl.channelHover(),
                plainResolver(displayName, url, title, liveSince));
    }

    /** Formats elapsed stream uptime concisely (e.g. {@code 45s}, {@code 12m}, {@code 1h 23m}). */
    public static String formatUptime(long liveSinceMillis, long nowMillis) {
        if (liveSinceMillis <= 0L || nowMillis <= liveSinceMillis) {
            return "0s";
        }
        long elapsedSeconds = (nowMillis - liveSinceMillis) / 1000L;
        if (elapsedSeconds < 60L) {
            return elapsedSeconds + "s";
        }
        long totalMinutes = elapsedSeconds / 60L;
        if (totalMinutes < 60L) {
            return totalMinutes + "m";
        }
        long hours = totalMinutes / 60L;
        long minutes = totalMinutes % 60L;
        return minutes == 0L ? hours + "h" : hours + "h " + minutes + "m";
    }

    /** Strips MiniMessage formatting tags, returning plain text. */
    public static String stripFormatting(String miniMessage) {
        if (miniMessage == null || miniMessage.isEmpty()) {
            return "";
        }
        try {
            return PlainTextComponentSerializer.plainText().serialize(MM.deserialize(miniMessage));
        } catch (Exception e) {
            return MM.stripTags(miniMessage);
        }
    }

    /** The live tag serialized for PlaceholderAPI (cached per config instance, thread-safe). */
    public String tagForPlaceholder() {
        PluginConfig c = cfg();
        CachedTag cached = this.cachedTag;
        if (cached != null && cached.config() == c) {
            return cached.value();
        }
        String value = switch (c.tagFormat()) {
            case MINIMESSAGE -> c.tagText();
            case PLAIN -> PlainTextComponentSerializer.plainText().serialize(MM.deserialize(c.tagText()));
            case LEGACY_SECTION -> LEGACY_SECTION.serialize(MM.deserialize(c.tagText()));
            case LEGACY_AMPERSAND -> LEGACY_AMPERSAND.serialize(MM.deserialize(c.tagText()));
        };
        this.cachedTag = new CachedTag(c, value);
        return value;
    }
}
