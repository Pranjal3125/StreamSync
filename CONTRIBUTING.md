# Contributing to StreamSync

Thanks for helping improve StreamSync.

## Before making changes

- Keep the plugin strictly **zero-NMS / pure Paper & Adventure API** so it remains compatible across Paper 26.2 and 26.3+.
- Keep YouTube polling asynchronous and zero-quota (do not block the main server thread with HTTP I/O).
- Preserve safe `softdepend` behavior when `LuckPerms` or `PlaceholderAPI` are absent.

## Development

Requirements:

- Java 25 (JDK 25)
- Maven 3.9+
- Paper 26.2 / 26.3 server for runtime testing

Build locally:

```bash
mvn --batch-mode clean test package
```

GitHub Actions compiles, runs the JUnit 5 test suite, and verifies the packaged plugin JAR (`plugin.yml` and `dev/streamsync/StreamSyncPlugin.class`) on pushes to `main`, pull requests, and manual dispatches.

## Pull request checklist

- [ ] Describe the issue and player/admin behavior change clearly.
- [ ] Keep command usage, permissions, and PlaceholderAPI placeholders updated in `README.md`.
- [ ] Verify `/streamsync reload` cleans up scheduled reminder tasks without leaking duplicate timers.
- [ ] Test both with and without `LuckPerms` and `PlaceholderAPI` installed.
- [ ] Never commit server configs containing private player data or webhook tokens.
