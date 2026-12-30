# Agent & Contributor Rules (`ggp-repository`)

Read `../ggp-appengine/COMPATIBILITY.md` before changing routes, storage, headers, or game files.

## Non-Negotiable Invariants
1. **Published GDL rulesheets (`.kif`) are strictly immutable**:
   - **Never** edit or delete an existing `.kif` file under `war/root/games/`.
   - To fix a game's rules, add a new version directory (`v1/`, `v2/`, ...) with updated `METADATA` (`"version": N`) and append the new `.kif` hash to `published-gdl-sha256.manifest`.
   - Non-rulesheet assets (`.xsl` stylesheets, `.js` UIs, `.txt` descriptions) may be updated in place.
2. **Read-only HTTP surface**: Never add mutating endpoints (`POST`/`PUT`/`DELETE`) that overwrite published game data, and always serve `.kif` rulesheets verbatim.
3. **`games.ggp.org` read API backwards compatibility**:
   - Keep `secure: optional` in `app.yaml` (plain `http://` and `https://` must both work for older `ggp-base` `CloudGameRepository` clients; no HSTS).
   - Preserve `/<repo>/games/`, `/<repo>/games/metadata`, `/<repo>/games/<key>/`, `/<repo>/games/<key>/v<N>/`, version fallback (`vN` → `v0`), and `/base/resources/*`.
   - Match incoming request scheme (`http://` vs `https://`) in XSLT `&ROOT;` injection, and keep rate limits high enough for cold `CloudGameRepository` full syncs.

Run `../ggp-appengine/tools/ggp check` before committing or deploying.
