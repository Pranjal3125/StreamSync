package dev.streamsync.youtube;

import dev.streamsync.StreamSyncPlugin;
import dev.streamsync.config.PluginConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects whether a YouTube channel is live by fetching its public /live page with Java's built-in
 * {@link HttpClient} (fully asynchronous - never touches the main thread). Uses no API key and no quota.
 *
 * <p>When a channel is live, https://www.youtube.com/@handle/live serves the watch page of the current
 * broadcast: canonical link = watch?v=ID and the {@code ytInitialPlayerResponse} metadata reports an active
 * live broadcast. When it is not live, the channel page, a VOD, or an upcoming waiting room is served instead.</p>
 */
public final class YouTubeLiveChecker implements AutoCloseable {

    public static final String DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    public static final String DEFAULT_ACCEPT_LANGUAGE = "en-US,en;q=0.9";
    public static final int DEFAULT_MAX_BODY_BYTES = 4_194_304;

    private static final Pattern LINK_TAG = Pattern.compile("<link\\b([^>]*)>", Pattern.CASE_INSENSITIVE);
    private static final Pattern META_TAG = Pattern.compile("<meta\\b([^>]*)>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTML_ATTR = Pattern.compile(
            "([A-Za-z_:][A-Za-z0-9_.:-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))");
    private static final Pattern PLAYER_RESPONSE_START = Pattern.compile(
            "(?:\\bytInitialPlayerResponse\\b|ytInitialPlayerResponse[\"']\\s*\\])\\s*[:=]\\s*\\{");
    private static final Pattern VIDEO_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{11}$");
    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(x?[0-9A-Fa-f]+);");

    private final Supplier<PluginConfig.Detection> detectionSupplier;
    private final ExecutorService executor;
    private final HttpClient client;

    public YouTubeLiveChecker(StreamSyncPlugin plugin) {
        this(() -> plugin.pluginConfig().detection());
    }

    public YouTubeLiveChecker(Supplier<PluginConfig.Detection> detectionSupplier) {
        this.detectionSupplier = Objects.requireNonNull(detectionSupplier, "detectionSupplier");
        AtomicInteger counter = new AtomicInteger();
        this.executor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "StreamSync-HTTP-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .executor(executor)
                .build();
    }

    /** Checks the given /live URL. The returned future always completes normally (errors => ERROR result). */
    public CompletableFuture<LiveCheckResult> check(String liveUrl) {
        PluginConfig.Detection d = detectionSupplier.get();
        int timeoutSeconds = d != null && d.requestTimeoutSeconds() > 0 ? d.requestTimeoutSeconds() : 15;
        int maxBodyBytes = d != null && d.maxBodyBytes() > 0 ? d.maxBodyBytes() : DEFAULT_MAX_BODY_BYTES;
        String userAgent = d != null && d.userAgent() != null && !d.userAgent().isBlank()
                ? d.userAgent() : DEFAULT_USER_AGENT;
        String acceptLanguage = d != null && d.acceptLanguage() != null && !d.acceptLanguage().isBlank()
                ? d.acceptLanguage() : DEFAULT_ACCEPT_LANGUAGE;
        String consentCookie = d == null ? "" : d.consentCookie();

        HttpRequest request;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(liveUrl))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("User-Agent", userAgent)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", acceptLanguage)
                    .GET();
            if (consentCookie != null && !consentCookie.isBlank()) {
                builder.header("Cookie", consentCookie);
            }
            request = builder.build();
        } catch (IllegalArgumentException e) {
            return CompletableFuture.completedFuture(LiveCheckResult.error("invalid URL " + liveUrl));
        }

        AtomicBoolean limitExceeded = new AtomicBoolean(false);
        HttpResponse.BodyHandler<String> boundedHandler = responseInfo ->
                new BoundedUtf8BodySubscriber(maxBodyBytes, limitExceeded);

        try {
            return client.sendAsync(request, boundedHandler)
                    .orTimeout(timeoutSeconds + 10L, TimeUnit.SECONDS)
                    .handle((response, error) -> {
                        if (limitExceeded.get() || hasCause(error, BodyLimitExceededException.class)) {
                            return LiveCheckResult.error("Response exceeded max-body-bytes limit (" + maxBodyBytes + ")");
                        }
                        if (error != null) {
                            Throwable cause = error.getCause() != null ? error.getCause() : error;
                            return LiveCheckResult.error(cause.getClass().getSimpleName() + ": " + cause.getMessage());
                        }
                        return interpret(response);
                    });
        } catch (Exception e) {
            return CompletableFuture.completedFuture(LiveCheckResult.error("request failed: " + e.getMessage()));
        }
    }

    private static LiveCheckResult interpret(HttpResponse<String> response) {
        String host = response.uri().getHost();
        if (host != null && host.startsWith("consent.")) {
            return LiveCheckResult.error("redirected to the cookie consent page (adjust detection.consent-cookie)");
        }
        int code = response.statusCode();
        if (code == 404) {
            return LiveCheckResult.notLive("channel not found (404)");
        }
        if (code == 429) {
            int retryAfter = parseRetryAfterSeconds(response.headers().firstValue("Retry-After").orElse(null));
            return LiveCheckResult.error("HTTP 429 (rate limited)", retryAfter);
        }
        if (code != 200) {
            return LiveCheckResult.error("HTTP " + code);
        }
        return parse(response.body());
    }

    /** Parses a Retry-After header (delta-seconds or HTTP-date) into non-negative seconds. */
    static int parseRetryAfterSeconds(String header) {
        if (header == null || header.isBlank()) {
            return 0;
        }
        String trimmed = header.trim();
        try {
            long seconds = Long.parseLong(trimmed);
            if (seconds <= 0) {
                return 0;
            }
            return (int) Math.min(Integer.MAX_VALUE, seconds);
        } catch (NumberFormatException ignored) {
            // Try HTTP-date (RFC 1123)
        }
        try {
            Instant target = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            long diff = Duration.between(Instant.now(), target).getSeconds();
            if (diff <= 0) {
                return 0;
            }
            return (int) Math.min(Integer.MAX_VALUE, diff);
        } catch (DateTimeParseException ignored) {
            return 0;
        }
    }

    /** Parses a fetched /live page. Public for testing. */
    public static LiveCheckResult parse(String html) {
        if (html == null || html.isEmpty()) {
            return LiveCheckResult.error("empty response");
        }

        String playerJson = extractPlayerResponseJson(html);
        if (playerJson == null) {
            if (isInlineConsentWall(html)) {
                return LiveCheckResult.error("inline cookie consent wall (adjust detection.consent-cookie)");
            }
            if (isBotChallenge(html)) {
                return LiveCheckResult.error("bot/CAPTCHA challenge detected");
            }
        }

        String canonicalVideoId = extractCanonicalOrOgVideoId(html);
        String ogTitle = extractOgTitle(html);

        Map<String, Object> playerRoot = playerJson != null ? parseJsonObject(playerJson) : null;

        String videoId = canonicalVideoId;
        String title = null;
        boolean hasVideoDetails = false;

        if (playerRoot != null) {
            Map<String, Object> playability = asMap(playerRoot.get("playabilityStatus"));
            if (playability != null) {
                String status = asString(playability.get("status"));
                if ("LIVE_STREAM_OFFLINE".equalsIgnoreCase(status)) {
                    return LiveCheckResult.notLive("waiting room / stream offline (LIVE_STREAM_OFFLINE)");
                }
                if ("LOGIN_REQUIRED".equalsIgnoreCase(status)) {
                    String reason = asString(playability.get("reason"));
                    return LiveCheckResult.error(reason != null && !reason.isBlank()
                            ? "login required: " + reason
                            : "login required (LOGIN_REQUIRED)");
                }
                if ("ERROR".equalsIgnoreCase(status) || "UNPLAYABLE".equalsIgnoreCase(status)) {
                    String reason = asString(playability.get("reason"));
                    if (reason != null && reason.toLowerCase(Locale.ROOT).contains("bot")) {
                        return LiveCheckResult.error("bot check: " + reason);
                    }
                    return LiveCheckResult.notLive("stream unavailable (" + status + ")");
                }
            }

            Map<String, Object> videoDetails = asMap(playerRoot.get("videoDetails"));
            if (videoDetails != null) {
                hasVideoDetails = true;
                String detailsId = asString(videoDetails.get("videoId"));
                if (isValidVideoId(detailsId)) {
                    videoId = detailsId;
                }
                String detailsTitle = asString(videoDetails.get("title"));
                if (detailsTitle != null && !detailsTitle.isBlank()) {
                    title = detailsTitle;
                }
            }

            if (title == null) {
                title = ogTitle;
            }

            if (videoId == null) {
                if (html.contains("ytInitialData") || html.contains("\"channelMetadataRenderer\"")) {
                    return LiveCheckResult.notLive("channel page");
                }
                return LiveCheckResult.error("unrecognized page");
            }

            Map<String, Object> microformat = asMap(playerRoot.get("microformat"));
            Map<String, Object> renderer = microformat != null ? asMap(microformat.get("playerMicroformatRenderer")) : null;
            Map<String, Object> liveBroadcast = renderer != null ? asMap(renderer.get("liveBroadcastDetails")) : null;
            if (liveBroadcast == null) {
                liveBroadcast = asMap(playerRoot.get("liveBroadcastDetails"));
            }

            Boolean isLiveNow = liveBroadcast != null ? asBoolean(liveBroadcast.get("isLiveNow")) : null;
            Boolean isUpcoming = videoDetails != null ? asBoolean(videoDetails.get("isUpcoming")) : null;
            Boolean isLive = videoDetails != null ? asBoolean(videoDetails.get("isLive")) : null;

            if (Boolean.TRUE.equals(isLiveNow) && !Boolean.TRUE.equals(isUpcoming)) {
                return LiveCheckResult.live(videoId, title);
            }
            if (Boolean.FALSE.equals(isLiveNow)) {
                return LiveCheckResult.notLive("watch page is not live (isLiveNow=false)");
            }
            if (Boolean.TRUE.equals(isLive) && !Boolean.TRUE.equals(isUpcoming)) {
                return LiveCheckResult.live(videoId, title);
            }
            if (hasVideoDetails) {
                return LiveCheckResult.notLive("watch page is not live (upcoming or ended)");
            }
        }

        if (videoId == null) {
            if (html.contains("ytInitialData") || html.contains("\"channelMetadataRenderer\"")) {
                return LiveCheckResult.notLive("channel page");
            }
            return LiveCheckResult.error("unrecognized page");
        }

        return LiveCheckResult.notLive("watch page is not live (upcoming or ended)");
    }

    private static boolean isInlineConsentWall(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        return lower.contains("consent.youtube.com/save")
                || lower.contains("action=\"https://consent.youtube.com")
                || lower.contains("action='https://consent.youtube.com")
                || lower.contains("<title>before you continue to youtube</title>");
    }

    private static boolean isBotChallenge(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        return lower.contains("/sorry/index")
                || lower.contains("our systems have detected unusual traffic")
                || lower.contains("g-recaptcha");
    }

    private static String extractCanonicalOrOgVideoId(String html) {
        Matcher linkMatcher = LINK_TAG.matcher(html);
        while (linkMatcher.find()) {
            Map<String, String> attrs = parseHtmlAttributes(linkMatcher.group(1));
            String rel = attrs.get("rel");
            if (rel != null && hasToken(rel, "canonical")) {
                String href = attrs.get("href");
                String id = extractYouTubeVideoIdFromUrl(href);
                if (id != null) {
                    return id;
                }
            }
        }
        Matcher metaMatcher = META_TAG.matcher(html);
        while (metaMatcher.find()) {
            Map<String, String> attrs = parseHtmlAttributes(metaMatcher.group(1));
            String prop = attrs.getOrDefault("property", attrs.get("name"));
            if ("og:url".equalsIgnoreCase(prop)) {
                String id = extractYouTubeVideoIdFromUrl(attrs.get("content"));
                if (id != null) {
                    return id;
                }
            }
        }
        return null;
    }

    private static String extractOgTitle(String html) {
        Matcher metaMatcher = META_TAG.matcher(html);
        while (metaMatcher.find()) {
            Map<String, String> attrs = parseHtmlAttributes(metaMatcher.group(1));
            String prop = attrs.getOrDefault("property", attrs.get("name"));
            if ("og:title".equalsIgnoreCase(prop)) {
                String content = attrs.get("content");
                if (content != null && !content.isBlank()) {
                    return unescapeHtmlEntities(content.trim());
                }
            }
        }
        return null;
    }

    private static String extractYouTubeVideoIdFromUrl(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String unescaped = unescapeHtmlEntities(url.trim());
        String lower = unescaped.toLowerCase(Locale.ROOT);
        if (lower.startsWith("/") || lower.contains("youtube.com/") || lower.contains("youtu.be/")) {
            return YouTubeUrls.extractVideoId(unescaped);
        }
        return null;
    }

    private static Map<String, String> parseHtmlAttributes(String attrText) {
        Map<String, String> map = new LinkedHashMap<>();
        Matcher m = HTML_ATTR.matcher(attrText);
        while (m.find()) {
            String key = m.group(1).toLowerCase(Locale.ROOT);
            String val = m.group(2) != null ? m.group(2)
                    : (m.group(3) != null ? m.group(3) : m.group(4));
            if (val != null) {
                map.putIfAbsent(key, val);
            }
        }
        return map;
    }

    private static boolean hasToken(String value, String target) {
        for (String token : value.trim().split("\\s+")) {
            if (token.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Extracts the balanced JSON object assigned to {@code ytInitialPlayerResponse} while tracking JSON
     * string literals and backslash escapes so braces inside titles/descriptions never corrupt depth.
     * Validates each candidate with {@link #parseJsonObject(String)} so bogus mentions in earlier scripts
     * (such as {@code ytInitialData}) do not shadow the real player response object.
     */
    static String extractPlayerResponseJson(String html) {
        Matcher m = PLAYER_RESPONSE_START.matcher(html);
        String firstValidJson = null;
        while (m.find()) {
            int braceStart = m.end() - 1;
            String extracted = extractBalancedJsonObject(html, braceStart);
            if (extracted == null) {
                continue;
            }
            Map<String, Object> parsed = parseJsonObject(extracted);
            if (parsed == null) {
                continue;
            }
            if (hasPlayerResponseStructure(parsed)) {
                return extracted;
            }
            if (firstValidJson == null) {
                firstValidJson = extracted;
            }
        }
        return firstValidJson;
    }

    private static boolean hasPlayerResponseStructure(Map<String, Object> root) {
        return root.containsKey("playabilityStatus")
                || root.containsKey("videoDetails")
                || root.containsKey("liveBroadcastDetails")
                || root.containsKey("microformat")
                || root.containsKey("streamingData");
    }

    static String extractBalancedJsonObject(String text, int startIndex) {
        if (startIndex < 0 || startIndex >= text.length() || text.charAt(startIndex) != '{') {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = startIndex; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return text.substring(startIndex, i + 1);
                    }
                }
            }
        }
        return null;
    }

    private static boolean isValidVideoId(String id) {
        return id != null && VIDEO_ID_PATTERN.matcher(id).matches();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static String asString(Object obj) {
        return obj instanceof String s ? s : null;
    }

    private static Boolean asBoolean(Object obj) {
        return obj instanceof Boolean b ? b : null;
    }

    private static String unescapeHtmlEntities(String s) {
        if (s == null || s.indexOf('&') < 0) {
            return s;
        }
        String decoded = s.replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">");
        if (decoded.indexOf('&') < 0) {
            return decoded;
        }
        Matcher m = NUMERIC_ENTITY.matcher(decoded);
        StringBuilder sb = new StringBuilder(decoded.length());
        while (m.find()) {
            String num = m.group(1);
            try {
                int cp = num.startsWith("x") || num.startsWith("X")
                        ? Integer.parseInt(num.substring(1), 16)
                        : Integer.parseInt(num, 10);
                if (Character.isValidCodePoint(cp)) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(new String(Character.toChars(cp))));
                    continue;
                }
            } catch (NumberFormatException ignored) {
                // keep literal
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static Map<String, Object> parseJsonObject(String json) {
        try {
            Object parsed = new JsonReader(json).readValue(0);
            return asMap(parsed);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        Throwable cur = error;
        int guard = 0;
        while (cur != null && guard++ < 16) {
            if (type.isInstance(cur)) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    @Override
    public void close() {
        try {
            client.shutdownNow();
        } catch (Throwable ignored) {
            // best effort
        }
        executor.shutdownNow();
    }

    private static final class BodyLimitExceededException extends IOException {
        BodyLimitExceededException(int maxBytes) {
            super("Response exceeded max-body-bytes limit (" + maxBytes + ")");
        }
    }

    /**
     * Bounded UTF-8 body subscriber that tracks bytes read incrementally and aborts immediately when
     * {@code maxBytes} is exceeded rather than buffering unbounded payloads in memory.
     */
    private static final class BoundedUtf8BodySubscriber implements HttpResponse.BodySubscriber<String> {
        private final int maxBytes;
        private final AtomicBoolean limitExceeded;
        private final CompletableFuture<String> bodyFuture = new CompletableFuture<>();
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        private long totalBytes;
        private boolean finished;

        BoundedUtf8BodySubscriber(int maxBytes, AtomicBoolean limitExceeded) {
            this.maxBytes = maxBytes;
            this.limitExceeded = limitExceeded;
        }

        @Override
        public CompletionStage<String> getBody() {
            return bodyFuture;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (finished) {
                return;
            }
            for (ByteBuffer buf : items) {
                int remaining = buf.remaining();
                if (totalBytes + remaining > maxBytes) {
                    finished = true;
                    limitExceeded.set(true);
                    subscription.cancel();
                    bodyFuture.completeExceptionally(new BodyLimitExceededException(maxBytes));
                    return;
                }
                byte[] chunk = new byte[remaining];
                buf.get(chunk);
                buffer.write(chunk, 0, chunk.length);
                totalBytes += remaining;
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable throwable) {
            if (!finished) {
                finished = true;
                bodyFuture.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!finished) {
                finished = true;
                bodyFuture.complete(buffer.toString(StandardCharsets.UTF_8));
            }
        }
    }

    /** Minimal recursive-descent JSON reader for ytInitialPlayerResponse payloads. */
    private static final class JsonReader {
        private static final int MAX_DEPTH = 128;
        private final String s;
        private int pos;

        JsonReader(String s) {
            this.s = s;
        }

        Object readValue(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON depth limit exceeded");
            }
            skipWs();
            if (pos >= s.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> readObject(depth + 1);
                case '[' -> readArray(depth + 1);
                case '"' -> readString();
                case 't' -> readLiteral("true", Boolean.TRUE);
                case 'f' -> readLiteral("false", Boolean.FALSE);
                case 'n' -> readLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield readNumber();
                    }
                    throw new IllegalArgumentException("Unexpected char '" + c + "' at " + pos);
                }
            };
        }

        private Map<String, Object> readObject(int depth) {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = readString();
                skipWs();
                expect(':');
                Object val = readValue(depth);
                map.put(key, val);
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    return map;
                } else {
                    throw new IllegalArgumentException("Expected ',' or '}' at " + pos);
                }
            }
        }

        private List<Object> readArray(int depth) {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWs();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue(depth));
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    return list;
                } else {
                    throw new IllegalArgumentException("Expected ',' or ']' at " + pos);
                }
            }
        }

        private String readString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new IllegalArgumentException("Unterminated escape");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > s.length()) {
                                throw new IllegalArgumentException("Invalid unicode escape");
                            }
                            int code = Integer.parseInt(s, pos, pos + 4, 16);
                            sb.append((char) code);
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Object readLiteral(String lit, Object value) {
            if (s.startsWith(lit, pos)) {
                pos += lit.length();
                return value;
            }
            throw new IllegalArgumentException("Invalid literal at " + pos);
        }

        private Number readNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') {
                pos++;
            }
            while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                pos++;
            }
            boolean isFloat = false;
            if (pos < s.length() && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            }
            String num = s.substring(start, pos);
            try {
                return isFloat ? Double.parseDouble(num) : Long.parseLong(num);
            } catch (NumberFormatException e) {
                return Double.parseDouble(num);
            }
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private void expect(char expected) {
            if (pos >= s.length() || s.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at " + pos);
            }
            pos++;
        }

        private boolean peek(char c) {
            return pos < s.length() && s.charAt(pos) == c;
        }
    }
}
