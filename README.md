<div align="center">

# StreamSync

### Zero-Quota YouTube Live Detection · Streamer GUI · LuckPerms, TAB & Discord Integration

A lightweight, production-ready **Paper 26.2 & Paper 26.3** plugin for automatic YouTube live-stream detection, clickable chat announcements, a paginated streamer GUI, **LuckPerms + PlaceholderAPI (TAB)** integration, and optional **Discord webhook notifications** — compiled into a single `.jar` using pure Paper & Adventure APIs (no NMS, no `CraftBukkit`, no reflection).

![Java](https://img.shields.io/badge/Java-25-orange?logo=openjdk)
![Platform](https://img.shields.io/badge/Platform-Paper%2026.2%20%7C%2026.3-313131?logo=minecraft)
![Build](https://img.shields.io/badge/CI-GitHub%20Actions-blue?logo=githubactions)

</div>

---

## Contents

- [Compatibility](#compatibility)
- [Features](#features)
- [Commands & Permissions](#commands--permissions)
- [PlaceholderAPI Placeholders](#placeholderapi-placeholders)
- [Building](#building)
- [LuckPerms & TAB Setup](#luckperms--tab-setup)
- [Discord Webhook Notifications](#discord-webhook-notifications)
- [Migrating from YouTubeLive](#migrating-from-youtubelive)

## Compatibility
- **Server:** Paper **26.2** and **26.3** (`api-version: '26.2'`)
- **Java:** **JDK 25**
- **Optional Hooks (`softdepend`):** `LuckPerms`, `PlaceholderAPI` (for `TAB`, chat plugins, etc.)

## Features
- **Zero-Quota YouTube Detection:** Asynchronously polls each streamer's `/live` page (`https://www.youtube.com/@handle/live` or `/channel/UC.../live`) using Java's built-in `HttpClient` — no YouTube Data API key or quota burn.
  - Scoped JSON extraction (`ytInitialPlayerResponse`) avoids false positives from recommended sidebar streams and detects waiting rooms (`LIVE_STREAM_OFFLINE`), bot/consent walls, stream titles, and HTTP 429 `Retry-After` / error exponential backoff (`detection.max-backoff-seconds`, `detection.max-body-bytes`).
- **Disconnect-Safe:** Auto-detected streams remain active if a streamer crashes or disconnects on Minecraft while still live on YouTube. Manual `/streamsync` sessions include a configurable 5-minute (`300s`) reconnect grace period.
- **Announcements & Reminders:**
  - Instant server-wide Adventure MiniMessage announcement with clickable `ClickEvent.openUrl` + `HoverEvent.showText`, `<title>` / `<uptime>` placeholders, and optional sound.
  - Per-streamer **25-minute** recurring reminder (`reminder-interval-minutes: 25`) with automatic cleanup when the stream ends, `/streamsync off` runs, or the plugin disables/reloads.
- **Interactive Streamer GUI (`/streams` / `/streamsync gui`):**
  - Displays player heads (`SkullMeta#setOwningPlayer`) with `setEnchantmentGlintOverride(true)` for live streamers.
  - Supports `<title>` and `<uptime>` placeholders in lore, click-cooldown protection, and automatic GUI reopen on `/streamsync reload` when `gui.size` or `gui.title` changes.
- **LuckPerms & TAB Integration:**
  - Safely adds/removes the `streamsync_live` group or temporary prefix/suffix node (`UserManager#modifyUser`, works offline too) only when nodes actually change, preserving contextual/expiring nodes and existing ranks.
- **Optional Discord Webhook Notifications:**
  - Built-in asynchronous `HttpClient` webhook sender (`discord.enabled: false` by default) with strict Discord HTTPS URL validation and customizable embed title/description templates.

## Commands & Permissions
Primary command: `/streamsync` (aliases: `/ssync`, `/live`)  
GUI command: `/streams` (aliases: `/ssstreams`, `/livestreams`)

| Command | Description | Permission |
| --- | --- | --- |
| `/streamsync setchannel <url\|@handle>` | Link your YouTube channel for auto-detection & GUI | `streamsync.use` |
| `/streamsync <display_name> [stream_url]` | Manually start/update live mode immediately | `streamsync.use` |
| `/streamsync off` | Stop live mode and clear tags/timers | `streamsync.use` |
| `/streamsync status` | View your own channel link, live state, title, uptime, and last check | `streamsync.use` |
| `/streamsync status <player>` | Inspect another streamer's status and last check diagnostic | `streamsync.admin` |
| `/streamsync admin setchannel <player> <url\|@handle>` | Link a channel for an online or registered player | `streamsync.admin` |
| `/streamsync admin off <player>` | Force-stop live mode for a streamer | `streamsync.admin` |
| `/streamsync admin remove <player>` | Remove a streamer completely (timers, tags, backoff, and `data.yml`) | `streamsync.admin` |
| `/streamsync admin check [player]` | Trigger an immediate live check for one or all linked streamers | `streamsync.admin` |
| `/streams` or `/streamsync gui` | Open the interactive streamers GUI | `streamsync.use` |
| `/streamsync reload` | Reload `config.yml` and `data.yml` safely | `streamsync.admin` |

## PlaceholderAPI Placeholders
| Placeholder | Output |
| --- | --- |
| `%streamsync_tag%` | Formatted live tag from `config.yml` while live, empty string when offline |
| `%streamsync_status%` | `LIVE` or `OFFLINE` |
| `%streamsync_url%` | Active stream URL when live, channel URL when offline, empty if unlinked |
| `%streamsync_name%` | Streamer display name (falls back to Minecraft player name) |
| `%streamsync_title%` | Current stream title while live, empty when offline |
| `%streamsync_uptime%` | Formatted stream uptime (e.g., `45s`, `12m`, `1h 23m`) while live, empty when offline |
| `%streamsync_is_live%` | `true` or `false` |
| `%streamsync_live_count%` | Total number of streamers currently live |

## Building
Requires **JDK 25** and **Maven**:
```bash
mvn --batch-mode --no-transfer-progress clean test package
```
The compiled plugin jar is output to `target/StreamSync-1.0.0.jar`.

## LuckPerms & TAB Setup
1. **LuckPerms:** By default (`luckperms.mode: group`, `create-group-if-missing: true`), the plugin creates the `streamsync_live` group automatically with the ` &c[&fLIVE&c]` suffix (leaving your rank prefix like `Admin` intact). Or create it manually:
   ```text
   /lp creategroup streamsync_live
   /lp group streamsync_live meta setsuffix 1000 " &c[&fLIVE&c]"
   ```
   *(Prefer direct user prefix/suffix without a group? Set `luckperms.mode: meta-prefix` or `meta-suffix` in `config.yml`.)*
   Grant streamers `streamsync.use` and admins `streamsync.admin`.
2. **TAB (`plugins/TAB/groups.yml`):** Append `%streamsync_tag%` to `tabsuffix` and `tagsuffix` in `_DEFAULT_` (and any group overrides) so it renders as `Admin PlayerName [LIVE]`:
   ```yaml
   _DEFAULT_:
     tabprefix: "%luckperms-prefix%"
     tagprefix: "%luckperms-prefix%"
     tabsuffix: "%streamsync_tag%"
     tagsuffix: "%streamsync_tag%"
     customtabname: "%player%"
     customtagname: "%player%"
   ```
   Then run `/tab reload`.

## Discord Webhook Notifications
Enable optional Discord embed notifications in `config.yml`:
```yaml
discord:
  enabled: true
  webhook-url: "https://discord.com/api/webhooks/YOUR_ID/YOUR_TOKEN"
  username: "StreamSync"
  embed-color: "#FF3B3B"
  announce-start: true
  announce-end: false
  start-title: "<player> is LIVE on YouTube!"
  start-description: "<title>\n<url>"
  end-title: "<player>'s YouTube stream ended"
  end-description: "Streamed for <uptime>."
```
Then run `/streamsync reload`.

## Migrating from YouTubeLive
If upgrading an existing server from legacy `YouTubeLive`:
1. **Plugin JAR & Data Folder:** Remove `plugins/YouTubeLive-*.jar`, install `plugins/StreamSync-1.0.0.jar`, and copy `plugins/YouTubeLive/data.yml` to `plugins/StreamSync/data.yml` (`data.yml` uses the same `streamers.<uuid>.*` schema).
2. **Permissions:** Replace `youtubelive.use` -> `streamsync.use` and `youtubelive.admin` -> `streamsync.admin` in LuckPerms.
3. **LuckPerms Group:** Update any custom group setup from `yt-live` to `streamsync_live` (or set `luckperms.group` in `plugins/StreamSync/config.yml`).
4. **PlaceholderAPI / TAB:** Replace `%youtubelive_*%` placeholders (e.g. `%youtubelive_tag%`) with `%streamsync_*%` (`%streamsync_tag%`, `%streamsync_status%`, `%streamsync_url%`, `%streamsync_name%`, `%streamsync_title%`, `%streamsync_uptime%`, `%streamsync_is_live%`, `%streamsync_live_count%`).
5. **Commands:** `/live` continues to work as an alias of `/streamsync` (`/ssync`, `/live`).
