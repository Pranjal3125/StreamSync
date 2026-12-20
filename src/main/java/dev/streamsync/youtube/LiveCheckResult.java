package dev.streamsync.youtube;

/** Result of a single live check. */
public record LiveCheckResult(Status status, String videoId, String detail, String title, int retryAfterSeconds) {

    public enum Status {
        /** The channel is broadcasting right now. */
        LIVE,
        /** The channel is definitely not live (channel page, VOD, upcoming premiere/stream). */
        NOT_LIVE,
        /** Unknown (network error, rate limit, consent wall...). State is left unchanged. */
        ERROR
    }

    public LiveCheckResult(Status status, String videoId, String detail) {
        this(status, videoId, detail, null, 0);
    }

    public static LiveCheckResult live(String videoId) {
        return new LiveCheckResult(Status.LIVE, videoId, "live", null, 0);
    }

    public static LiveCheckResult live(String videoId, String title) {
        String normalizedTitle = (title == null || title.isBlank()) ? null : title;
        return new LiveCheckResult(Status.LIVE, videoId, "live", normalizedTitle, 0);
    }

    public static LiveCheckResult notLive(String detail) {
        return new LiveCheckResult(Status.NOT_LIVE, null, detail, null, 0);
    }

    public static LiveCheckResult error(String detail) {
        return new LiveCheckResult(Status.ERROR, null, detail, null, 0);
    }

    public static LiveCheckResult error(String detail, int retryAfterSeconds) {
        return new LiveCheckResult(Status.ERROR, null, detail, null, Math.max(0, retryAfterSeconds));
    }

    /** https://www.youtube.com/watch?v=VIDEO_ID (only valid when LIVE). */
    public String watchUrl() {
        return videoId == null ? null : YouTubeUrls.watchUrl(videoId);
    }
}
