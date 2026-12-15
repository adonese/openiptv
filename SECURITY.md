# Reporting a security problem

Use **Security → Report a vulnerability** in the hosting repository when private vulnerability reporting is available. If it is unavailable, ask the maintainer for a private reporting channel without describing the issue publicly.

Share the affected component, source revision, expected behavior, impact and a minimal reproduction using synthetic data. Use your own local test setup. Avoid testing against other people's accounts or services.

Keep the following out of public reports and patches.

- Playlists, authenticated stream URLs, subscription details, device codes and QR images
- Cookies, tokens, authorization headers, session files, database snapshots and signing material
- Raw network traces, private hostnames, viewer names, watch history, screenshots and device identifiers

If a real credential has been shared, revoke or rotate it with the issuing service and notify the affected operator privately. Removing the visible text alone cannot retract copies.
