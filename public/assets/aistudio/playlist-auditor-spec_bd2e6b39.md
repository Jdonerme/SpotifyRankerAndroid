# Spotify Ranker — Playlist Consistency Auditor Specification (Native Android)

Standalone feature, UX, and engineering specification for the **Playlist Consistency Auditing** component of **Spotify Ranker**, designed as a companion to `docs/elo-ranker-roadmap-plan.md` for building the dedicated native Android (Kotlin + Jetpack Compose) app.

---

## 1. Purpose & Core Capabilities

The Auditing component keeps a user's multi-tier Spotify playlist hierarchy strictly synchronized without manual spreadsheet checks. It runs reliably in the background on Android, survives API rate limits and quota caps by surfacing partial results safely, and lets the user resolve discrepancies directly from the audit list with one-click Spotify write actions.

### Core Feature Checklist
- **4-Tier vs. Cumulative & Liked Songs Consistency Engine** with track relinking (`linked_from`) support.
- **Role + Live Playlist Name Formatting** (e.g., `Tier 1 (All-Time Favorites)`, `Cumulative 1-2 (Top Mix)`).
- **One-Click Discrepancy Resolution**: Add missing tracks, assign extra tracks to an eligible tier or remove them from cumulative playlists, and remove exact cross-tier duplicates from specific tiers.
- **Dedicated Same-Recording Version Duplicates Tab**: Surfaces duplicate masters across releases (Album vs. Single via ISRC) and Local-file vs. Spotify-track pairs while excluding genuinely different musical recordings (live, remix, acoustic, demo, re-recorded, etc.).
- **Paced 2026 Spotify Web API Client**: `limit=50`, `150ms` inter-page pacing, `items`/`item` schema with `/tracks` fallback, automatic `Retry-After` retry for transient `429`s, and fail-fast `QUOTA_EXCEEDED` handling with exact local reset clock time.
- **Partial-Audit Resilience (Zero False Positives)**: Evaluates and displays whatever checks completed cleanly when an audit is interrupted mid-run.
- **Android WorkManager Background Execution + On-Device Snapshot Persistence**: Audits continue if the phone locks or switches apps and restore immediately on reopen.
- **Developer Cache Mode**: Local on-device playlist cache with write-through updates on fixes so testing and repeated runs consume zero extra Spotify API calls.

---

## 2. Playlist Hierarchy & Consistency Rules

### Default Playlist Configuration & Sanitization
All playlist inputs accept raw IDs, Spotify URIs (`spotify:playlist:{id}`), or full share links (`https://open.spotify.com/playlist/{id}?si=...&pt=...`). Query strings and URL prefixes are stripped automatically before saving.

| Role | Default Sanitized ID | Required? | Consistency Rule |
| :--- | :--- | :--- | :--- |
| **Tier 1** | `3OuY5SBIb6QQUTUPE38rVw` | Yes | Source tier (highest priority) |
| **Tier 2** | `3snlbMRwf8QgHFyAhypHFb` | Yes | Source tier |
| **Tier 3** | `0eFhsfXXkBEprT6I8wsN9Q` | Yes | Source tier |
| **Tier 4** | *(blank by default)* | Optional | When set, included in Liked Songs & duplicate checks; skipped cleanly when blank |
| **Cumulative 1–2** | `1Rz7T2I45c2BsWPtgwOgXU` | Yes | Must equal `Tier 1 ∪ Tier 2` (flags both Missing and Extra) |
| **Cumulative 1–3** | `26qkIrdsW11IJinhck996S` | Yes | Must equal `Tier 1 ∪ Tier 2 ∪ Tier 3` (flags both Missing and Extra) |
| **Liked Songs** | User Library (`/v1/me/tracks`) | Built-in | Must be a superset of `Tier 1 ∪ Tier 2 ∪ Tier 3 (∪ Tier 4)` (flags Missing only; never flags Extra) |

> [!NOTE]
> **Confirmed Hierarchy Decision**: Keep **Liked Songs** as the 1–4 superset without introducing a separate Cumulative 1–4 playlist ID.

### Display Label Formatting
- Fetch each playlist's live display name (`GET /v1/playlists/{id}?fields=name`).
- Format labels as `Role (Playlist Name)` — for example `Tier 1 (All-Time Favorites)` or `Cumulative 1-2 (Top Mix)`.
- If the fetched name is blank or matches the role string (case-insensitive), display just `Role`.

### Discrepancy Detection Rules

1. **Track Identity & Relinking**:
   - Build lookup sets containing both `track.id` and `track.linked_from.id` (when present) so Spotify region/reissue relinks do not trigger false missing/extra alerts.
2. **Missing from Cumulative Playlists**:
   - Any track in `Tier 1 ∪ Tier 2` absent from `Cumulative 1–2` → records `sourceTiers` and `targetPlaylist = Cumulative 1–2`.
   - Any track in `Tier 1 ∪ Tier 2 ∪ Tier 3` absent from `Cumulative 1–3` → records `sourceTiers` and `targetPlaylist = Cumulative 1–3`.
   - Any track in `Tier 1 ∪ Tier 2 ∪ Tier 3 ∪ Tier 4` absent from `Liked Songs` → records `sourceTiers` and `targetPlaylist = Liked Songs`.
3. **Extra Tracks in Cumulative Playlists**:
   - Any track in `Cumulative 1–2` absent from `Tier 1 ∪ Tier 2` → eligible tiers = `[Tier 1, Tier 2]`.
   - Any track in `Cumulative 1–3` absent from `Tier 1 ∪ Tier 2 ∪ Tier 3` → eligible tiers = `[Tier 1, Tier 2, Tier 3]`.
4. **Exact Duplicates Across Tiers**:
   - Any `track.id` present in 2 or more configured Tier playlists → lists every `TierOption` (`key`, `label`, `playlistId`) where it appears.
5. **Same-Recording Version Duplicates (Separate Tab — Excluded from Exact Discrepancy Count)**:
   - Detects distinct track IDs across Tier playlists that represent the **same master recording** (e.g., Album version vs. Single version, or Local file vs. Spotify track) without falsely matching distinct performances.
   - **Pass 1 — Exact ISRC Match**: Group occurrences across Tier playlists by normalized uppercase `external_ids.isrc`. Flag any ISRC with `≥ 2` distinct `track.id`s (`reason = isrc`, label `Same recording · ISRC {code}`).
   - **Pass 2 — Local File / Missing-ISRC Heuristic**:
     - Normalize base title: lowercase, strip diacritics, strip packaging-only parentheticals and trailing `" - ..."` suffixes (`Remaster`, `Remastered`, `2021 Remaster`, `Single Version`, `Album Version`, `Explicit`, `Clean`, `Bonus Track`, `Deluxe Edition`, `Anniversary Edition`, `Mono`, `Stereo`, `feat./ft.`) **only** when they do not contain a different-recording keyword.
     - Normalize primary artist: take first artist before `,`, lowercase, strip diacritics, drop leading `"the "`.
     - Extract a **recording-variant signature** across both track title and album name to guarantee distinct musical recordings never collide:
       - `live`: `\blive\b`, `concert`, `unplugged`, `tiny desk`, `tour`, or album matching `live at`, `live from`, `live in`, `mtv unplugged`, `tiny desk`.
       - `acoustic`: `acoustic`, `stripped`.
       - `remix`: `remix`, `mix`, `vip`, `dub`, `club`.
       - `demo`: `demo`, `session(s)`, `bbc`.
       - `instrumental`: `instrumental`, `karaoke`, `a cappella`, `acapella`.
       - `orchestral`: `orchestral`, `symphonic`, `piano version`.
       - `edit`: `extended`, `radio edit`, `sped up`, `slowed`, `reverb`, `chopped`.
       - `alternate`: `alt/alternate version`, `commentary`, `cover`, `tribute`.
       - `rerecorded`: `re-recorded`, `taylor's version`.
     - Bucket by `(primaryArtist, baseTitle, variantSignature)`. Cluster occurrences only when:
       - Durations are within `±4000 ms` (if both durations are known).
       - Two tracks with **different non-empty ISRCs** are NEVER clustered together.
       - At least one track in the cluster is a local file (`spotify:local:`) or lacks an ISRC, and the cluster contains `≥ 2` distinct `track.id`s not already claimed by Pass 1.
     - Label as `Local file & Spotify track · same version & length` (`local-match`) or `Same recording · matching title, artist & length` (`title-duration`).

---

## 3. One-Click Fix Actions & Write-Through Cache

Every discrepancy row exposes direct resolution actions backed by Spotify Web API write endpoints (using 2026 `/items` and `/me/library` paths with automatic fallback to `/tracks` and `/me/tracks` on `400`/`404`/`405`):

| Discrepancy Type | User Actions | Spotify API Endpoint | Local & Cache Update |
| :--- | :--- | :--- | :--- |
| **Missing** (Playlist) | **Add** button (disabled for `spotify:local:`) | `POST /v1/playlists/{id}/items` (`{"uris":[uri]}`) | Remove row from `missingFromCumulative`; append track to cached target playlist |
| **Missing** (Liked Songs) | **Add** button (disabled for `spotify:local:`) | `PUT /v1/me/library?uris={uri}` (fallback `PUT /v1/me/tracks` `{"ids":[id]}`) | Remove row from `missingFromCumulative`; append track to cached `liked` entry |
| **Extra in Cumulative** | **Add to Tier** (expands inline picker of eligible tiers) | `POST /v1/playlists/{tierId}/items` | Remove resolved extra rows matching that track + eligible tier; append track to cached tier |
| **Extra in Cumulative** | **Remove** button | `DELETE /v1/playlists/{cumId}/items` (`{"items":[{"uri":uri}]}`) | Remove row from `extraInCumulative`; remove track from cached cumulative playlist |
| **Duplicate Across Tiers** | One **Remove from Tier X** button per tier | `DELETE /v1/playlists/{tierId}/items` | Remove that tier from the duplicate entry (and drop entry once `≤ 1` tier remains); remove from cached tier |
| **Same-Recording Version** | One **Remove** button per occurrence (shows tier, album/`Local file`, duration) | `DELETE /v1/playlists/{tierId}/items` | Remove occurrence from group (and drop group once `< 2` distinct track IDs remain); remove from cached tier |

### Write Permission Handling
- Check granted OAuth scopes for `playlist-modify-public`, `playlist-modify-private`, and `user-library-modify`.
- If missing (or if any write returns `403`), display an inline banner with a one-tap **Reconnect Spotify** action.
- Guard all mutations with a single in-flight busy key to prevent accidental double-taps, and show a concise success/error feedback bar after each action.

---

## 4. Spotify 2026 API Pacing, Rate Limits & Partial-Audit Resilience

### Optimal Sequential Fetch Order
To minimize burst rate limits and maximize completed checks even if quota runs out mid-audit, fetch playlists strictly sequentially (`limit=50`, `150 ms` pause between pages and between live playlists) in this order:

```text
1. Tier 1  ──►  2. Tier 2  ──►  3. Cumulative 1–2   (unlocks Cumulative 1–2 audit immediately)
                                      │
                                      ▼
4. Tier 3  ──►  5. Cumulative 1–3                   (unlocks Cumulative 1–3 & T1–T3 duplicates)
                                      │
                                      ▼
6. Tier 4 (optional)  ──►  7. Liked Songs           (largest library fetched last)
```

### Rate Limit (`429`) & Quota Policy
1. Parse the `Retry-After` response header (integer seconds or HTTP date) and parse the JSON error body for `error.reason == "QUOTA_EXCEEDED"` (or top-level `reason == "QUOTA_EXCEEDED"`).
2. **Standard Rate Limit (no `QUOTA_EXCEEDED`)**:
   - Automatically wait `Retry-After` seconds (defaulting to `2s` if header is missing).
   - Emit live progress note (`Rate limited — waiting Xs (retry N/3)…`).
   - Retry up to **3 times** before failing.
3. **Daily / Window Quota Exceeded (`QUOTA_EXCEEDED`)**:
   - **Do NOT retry**—halt live fetching immediately.
   - Format `Retry-After` in human-readable hours/minutes AND compute the user's **local reset clock time** (e.g., `h:mm a` if today, `EEE, h:mm a` if tomorrow):
     - Example: `Spotify API quota exceeded (429 QUOTA_EXCEEDED). Try again in 14 hours 22 minutes — resets around Tue, 9:15 AM (Retry-After: 51720s).`
4. **Mid-Pagination Partial Capture**:
   - If a playlist fails mid-pagination, attach `partialTracks` and `pagesFetched` to the error so the summary reports `stopped at N tracks` while preserving everything already completed.

### Partial-Audit Evaluation (Zero False Positives)
When an audit halts early after at least one playlist completed, run the consistency evaluator with a `completeness` map so **partial results are displayed alongside the error banner without generating false positives**:

- Compute **Missing from Cumulative 1–2** only if `cumulative12` completed.
- Compute **Extra in Cumulative 1–2** only if BOTH `tier1` and `tier2` completed.
- Compute **Missing from Cumulative 1–3** only if `cumulative13` completed.
- Compute **Extra in Cumulative 1–3** only if `tier1`, `tier2`, and `tier3` all completed.
- Compute **Missing from Liked Songs** only if `likedSongs` completed.
- Compute **Duplicates & Version Matches** whenever `≥ 2` tier playlists have data.
- Surface `completedChecks` and `incompletePlaylists` in an amber partial-results callout. If `totalDiscrepancies == 0` on a partial run, render **"Partial audit — no discrepancies found so far"** rather than **"All playlists synced"**.

---

## 5. Native Android Architecture, Background Execution & Cache Mode

```text
┌─────────────────────────────────────────────────────────────────────────┐
│                     Jetpack Compose Audit Screen                        │
│  Run Audit CTA · Progress Bar · Hierarchy Counts · Filter/Search Tabs   │
│  One-Click Fix Buttons · Version Duplicates Tab · Copy Markdown Report  │
└───────────────────────────────────┬─────────────────────────────────────┘
                                    │ StateFlow<AuditUiState>
                                    ▼
┌─────────────────────────────────────────────────────────────────────────┐
│                             AuditViewModel                              │
│  • Enqueues AuditWorker (WorkManager ExistingWorkPolicy.KEEP)           │
│  • Observes live progress via getWorkInfosForUniqueWorkFlow             │
│  • Executes one-click fixes + updates persisted snapshot & cache        │
└───────────────────┬───────────────────────────────┬─────────────────────┘
                    │                               │
                    ▼                               ▼
┌────────────────────────────────────┐  ┌─────────────────────────────────┐
│       AuditWorker (WorkManager)    │  │        AuditResultStore         │
│  • CoroutineWorker (runs when      │  │  • PlaylistConfig (Prefs)       │
│    screen locks or app backgrounds)│  │  • Last AuditResult + Error     │
│  • Reuses Developer Cache Mode     │  │    snapshot (survives restarts) │
│  • Writes final/partial snapshot   │  │  • Developer Cache Mode toggle  │
└───────────────────┬────────────────┘  │    & local playlist cache files │
                    │                   └───────────────┬─────────────────┘
                    ▼                                   │
┌───────────────────────────────────────────────────────┴─────────────────┐
│                PlaylistAuditor + SpotifyApiClient (OkHttp)              │
│  • Sequential limit=50 + 150ms pacing · 2026 /items + /tracks fallback  │
│  • 429 Retry-After (3x) vs fail-fast QUOTA_EXCEEDED + local reset time  │
│  • OAuth PKCE token refresh via SpotifyAuthManager (spotifyranker://)   │
└─────────────────────────────────────────────────────────────────────────┘
```

### Android Implementation Details
- **OAuth PKCE (`SpotifyAuthManager`)**:
  - Redirect URI: `spotifyranker://callback` (Chrome Custom Tabs + `singleTask` `MainActivity` deep-link intent filter).
  - S256 PKCE code verifier/challenge + random CSRF `state`, cleared immediately after single-use validation.
  - Scopes requested upfront for the full app: `playlist-read-private`, `playlist-read-collaborative`, `playlist-modify-public`, `playlist-modify-private`, `user-library-read`, `user-library-modify`, `user-read-recently-played`.
  - Auto-refreshes access tokens whenever within 60 seconds of expiry.
- **Background Audits (`AuditWorker`)**:
  - Uses `androidx.work:work-runtime-ktx` (`CoroutineWorker`).
  - Only attaches `NetworkType.CONNECTED` constraint when Developer Cache Mode is OFF (so fully cached audits can still run offline).
  - Persists both completed and partial results + any error message to `AuditResultStore` before returning `Result.success()` / `Result.failure()`, so results are always waiting when the user unlocks their phone.
- **Developer Cache Mode**:
  - Toggle in Settings (`cacheModeEnabled`).
  - Caches each playlist (`playlist_{id}` and `liked`) with track list, playlist display name, pages fetched, and timestamp.
  - Displays summary (`N playlists cached · M tracks · Updated time`) and a **Clear Cached Playlists** button.
  - Write-through updates on every Add/Remove fix keep the cache synchronized without invalidating the entire library.
  - Shared with Phase 1 Elo seeding so cached Tier/Modifier playlists cost zero API calls during testing.

---

## 6. UI/UX & Report Export Specification

- **Visual Theme**: Dark obsidian-emerald palette (`#0A0D0B` background, `#131815` cards, `#1DB954` Spotify emerald primary CTA, `#F59E0B` amber partial/missing accents, `#F43F5E` rose extra/error accents, `#38BDF8` sky duplicates, `#C4B5FD` violet version matches). Monospace `tabular-nums` for counts and timestamps; unboxed zero-pill metadata rows separated by `·`.
- **Audit Tab Layout**:
  1. **Control Card**: Primary **Run Audit** CTA (or **Configure Spotify in Settings** when signed out), active Developer Cache Mode indicator, live progress bar (`Fetching Tier 2 · Page 3 · 150 tracks`, `2 of 6 playlists complete`, plus rate-limit wait notes), and Error / Quota Exceeded banner.
  2. **Playlist Hierarchy Manifest**: Lists Tier 1–4, Cumulative 1–2, Cumulative 1–3, and Liked Songs with formatted `Role (Playlist Name)`, rule subtitle, track count, and `cached` / `partial` / `skipped` / `not fetched` status.
  3. **Findings Workspace**:
     - Header with total discrepancy count, audit timestamp, cache usage (`From cache (0 API calls)` or `X cached, Y live`), and **Copy Markdown Report** action (exports formatted summary + Missing / Extra / Exact Duplicates / Version Duplicates sections).
     - 4-column unboxed summary metrics (`Missing`, `Extra`, `Duplicates`, `Version Matches`).
     - Filter tabs (`All`, `Missing`, `Extra`, `Duplicates`, `Version Duplicates`) + instant search input filtering by track title, artist, playlist name, or album.
     - Grouped discrepancy lists with per-row fix buttons and external Spotify deep links.
     - Distinct empty states for **Ready to Audit**, **All Playlists Synced** (full clean run), and **Partial Audit — No Discrepancies Found So Far**.
