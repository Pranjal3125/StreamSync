package dev.streamsync.hook;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.config.PluginConfig;
import dev.streamsync.model.Streamer;
import dev.streamsync.text.TextService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Optional asynchronous Discord webhook notifier using Java's built-in {@link HttpClient} (zero external dependencies).
 * Validates webhook URLs against allowed Discord HTTPS endpoints to prevent SSRF or misconfiguration.
 */
public final class DiscordWebhookNotifier implements AutoCloseable {

    private static final Set<String> ALLOWED_HOSTS = Set.of(
            "discord.com",
            "discordapp.com",
            "ptb.discord.com",
            "canary.discord.com"
    );
    private static final Pattern WEBHOOK_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+$");
    private static final Pattern WEBHOOK_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private final Supplier<PluginConfig.DiscordSettings> settings;
    private final Logger logger;
    private final ExecutorService executor;
    private final HttpClient client;
    private final Predicate<String> urlValidator;

    public DiscordWebhookNotifier(StreamSyncPlugin plugin) {
        this(() -> Objects.requireNonNull(plugin, "plugin").pluginConfig().discord(), plugin.getLogger());
    }

    public DiscordWebhookNotifier(Supplier<PluginConfig.DiscordSettings> settings, Logger logger) {
        this(settings, logger, DiscordWebhookNotifier::isValidWebhookUrl);
    }

    DiscordWebhookNotifier(Supplier<PluginConfig.DiscordSettings> settings, Logger logger,
                           Predicate<String> urlValidator) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.logger = logger != null ? logger : Logger.getLogger(DiscordWebhookNotifier.class.getName());
        this.urlValidator = Objects.requireNonNull(urlValidator, "urlValidator");
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "StreamSync-Discord");
            t.setDaemon(true);
            return t;
        });
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .executor(executor)
                .build();
    }

    public CompletableFuture<Void> notifyStart(Streamer streamer) {
        if (streamer == null) {
            return CompletableFuture.completedFuture(null);
        }
        PluginConfig.DiscordSettings cfg = settings.get();
        if (cfg == null || !cfg.enabled() || !cfg.announceStart()) {
            return CompletableFuture.completedFuture(null);
        }
        return sendEmbed(cfg, streamer, cfg.startTitle(), cfg.startDescription(), streamer.liveSince());
    }

    public CompletableFuture<Void> notifyEnd(Streamer streamer) {
        if (streamer == null) {
            return CompletableFuture.completedFuture(null);
        }
        PluginConfig.DiscordSettings cfg = settings.get();
        if (cfg == null || !cfg.enabled() || !cfg.announceEnd()) {
            return CompletableFuture.completedFuture(null);
        }
        return sendEmbed(cfg, streamer, cfg.endTitle(), cfg.endDescription(), streamer.liveSince());
    }

    private CompletableFuture<Void> sendEmbed(PluginConfig.DiscordSettings cfg, Streamer streamer,
                                            String titleTemplate, String descriptionTemplate, long liveSince) {
        String webhookUrl = cfg.webhookUrl();
        if (!urlValidator.test(webhookUrl)) {
            logger.warning("Discord webhook skipped: invalid webhook-url (must be an https://discord.com/api/webhooks/... URL).");
            return CompletableFuture.completedFuture(null);
        }

        String player = streamer.displayNameOrName();
        String url = streamer.currentUrl() == null ? "" : streamer.currentUrl();
        String streamTitle = streamer.streamTitle() == null ? "" : streamer.streamTitle();
        String uptime = liveSince > 0L ? TextService.formatUptime(liveSince, System.currentTimeMillis()) : "";

        String embedTitle = formatPlain(titleTemplate, player, url, streamTitle, uptime);
        String embedDescription = formatPlain(descriptionTemplate, player, url, streamTitle, uptime);
        String username = TextService.stripFormatting(cfg.username()).trim();
        String avatarUrl = cfg.avatarUrl() == null ? "" : cfg.avatarUrl().trim();

        String payload = buildPayloadJson(username, avatarUrl, embedTitle, embedDescription, url, cfg.embedColor());

        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(webhookUrl.trim()))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .header("User-Agent", "StreamSync-Webhook/1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
        } catch (IllegalArgumentException e) {
            logger.warning("Discord webhook skipped: malformed URI.");
            return CompletableFuture.completedFuture(null);
        }

        try {
            return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .handle((response, error) -> {
                        if (error != null) {
                            logger.log(Level.WARNING, "Discord webhook request failed", error);
                        } else if (response.statusCode() < 200 || response.statusCode() >= 300) {
                            logger.warning("Discord webhook returned HTTP " + response.statusCode());
                        }
                        return null;
                    });
        } catch (Exception e) {
            logger.log(Level.WARNING, "Could not dispatch Discord webhook request", e);
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Validates that the URL is a strict HTTPS Discord webhook endpoint without userinfo or custom ports.
     */
    public static boolean isValidWebhookUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        if (uri.getRawUserInfo() != null) {
            return false;
        }
        if (uri.getPort() != -1) {
            return false;
        }
        String host = uri.getHost();
        if (host == null || !ALLOWED_HOSTS.contains(host.toLowerCase(Locale.ROOT))) {
            return false;
        }
        String rawPath = uri.getRawPath();
        String decodedPath = uri.getPath();
        if (rawPath == null || decodedPath == null
                || !rawPath.equals(decodedPath)
                || !rawPath.startsWith("/api/webhooks/")
                || rawPath.indexOf('%') >= 0
                || rawPath.indexOf('\\') >= 0
                || rawPath.contains("..")) {
            return false;
        }
        String rest = rawPath.substring("/api/webhooks/".length());
        String[] segments = rest.split("/", -1);
        if (segments.length != 2) {
            return false;
        }
        String idPart = segments[0];
        String tokenPart = segments[1];
        if (!WEBHOOK_ID_PATTERN.matcher(idPart).matches()
                || !WEBHOOK_TOKEN_PATTERN.matcher(tokenPart).matches()) {
            return false;
        }
        return !tokenPart.equals(".") && !tokenPart.equals("..");
    }

    static String formatPlain(String template, String player, String url, String title, String uptime) {
        if (template == null || template.isEmpty()) {
            return "";
        }
        TagResolver resolver = TagResolver.resolver(
                Placeholder.unparsed("player", player == null ? "" : player),
                Placeholder.unparsed("url", url == null ? "" : url),
                TagResolver.resolver("title", Tag.inserting(Component.text(title == null ? "" : title))),
                Placeholder.unparsed("uptime", uptime == null ? "" : uptime));
        try {
            Component rendered = MM.deserialize(template, resolver);
            return PlainTextComponentSerializer.plainText().serialize(rendered).trim();
        } catch (Exception e) {
            return TextService.stripFormatting(template).trim();
        }
    }

    static String buildPayloadJson(String username, String avatarUrl, String embedTitle,
                                   String embedDescription, String embedUrl, int embedColor) {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        boolean needComma = false;
        if (username != null && !username.isBlank()) {
            sb.append("\"username\":\"").append(escapeJson(username)).append('"');
            needComma = true;
        }
        if (avatarUrl != null && !avatarUrl.isBlank()) {
            if (needComma) {
                sb.append(',');
            }
            sb.append("\"avatar_url\":\"").append(escapeJson(avatarUrl)).append('"');
            needComma = true;
        }
        if (needComma) {
            sb.append(',');
        }
        sb.append("\"embeds\":[{");
        boolean embedComma = false;
        if (embedTitle != null && !embedTitle.isBlank()) {
            sb.append("\"title\":\"").append(escapeJson(embedTitle)).append('"');
            embedComma = true;
        }
        if (embedDescription != null && !embedDescription.isBlank()) {
            if (embedComma) {
                sb.append(',');
            }
            sb.append("\"description\":\"").append(escapeJson(embedDescription)).append('"');
            embedComma = true;
        }
        if (embedUrl != null && !embedUrl.isBlank()) {
            if (embedComma) {
                sb.append(',');
            }
            sb.append("\"url\":\"").append(escapeJson(embedUrl)).append('"');
            embedComma = true;
        }
        if (embedComma) {
            sb.append(',');
        }
        sb.append("\"color\":").append(Math.max(0, Math.min(0xFFFFFF, embedColor)));
        sb.append("}]}");
        return sb.toString();
    }

    static String escapeJson(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() + 16);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    @Override
    public void close() {
        client.shutdownNow();
        executor.shutdownNow();
    }
}
