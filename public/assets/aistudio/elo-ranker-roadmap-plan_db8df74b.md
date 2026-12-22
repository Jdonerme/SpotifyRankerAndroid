# Spotify Ranker — Unified 4-Phase Dynamic Elo & Playlist Management Plan

Evolve the existing **Spotify Playlist Auditor** into a dynamic Elo music ranking and playlist management system across **4 sequential phases**. This document works alongside `docs/playlist-auditor-spec.md` as the architectural blueprint for building the dedicated native Android (Kotlin + Jetpack Compose) app.

---

## User Review & Critical Decisions

> [!IMPORTANT]
> All confirmed design decisions and edge-case defaults are locked into this plan for the native Android implementation.

- **Confirmed — Target Platform Direction**: Phase 1 has been prototyped across both Web and the generated Android project in this repo as a reference; going forward, the project will be restarted as a **dedicated native Android (Kotlin + Jetpack Compose)** app using this plan alongside `docs/playlist-auditor-spec.md`.
- **Confirmed — Playlist Hierarchy**: Preserve the existing 4-tier hierarchy with **Liked Songs** as the 1–4 superset (Tiers 1–3 active by default, Tier 4 optional/configurable, Cumulative 1–2 and Cumulative 1–3 checked against Tiers 1+2 and 1+2+3, and no separate Cumulative 1–4 playlist ID).
- **Confirmed — Android OAuth Redirect URI**: Keep `spotifyranker://callback` so your existing Spotify Developer Dashboard configuration continues working without re-registration.
- **Confirmed — Modifier Stacking**: During Elo seeding, all matching modifier playlists stack **additively** (while preserving the "NOT in Tier 1" guard on **rank todo** and **Historic Favorites**).
- **Confirmed — Phase 2 Pairwise Matchmaking (Hybrid Blend)**: Do **not** treat `±150` Elo as a hard filter that drops diverse sessions. Instead, blend **in-session pairs (with a soft widening window)** and **nearby library anchors** from the full `TrackElo` database so every session yields 5–8 high-signal matchups regardless of Elo spread.
- **Recommended Default — Duplicate Tier Resolution During Seeding**: If a track currently appears in two Tier playlists (e.g., Tier 1 and Tier 2) before you run an audit cleanup, seeding assigns it to the **highest tier** (lowest tier number: Tier 1 beats Tier 2) and displays a non-blocking warning banner linking to the Audit tab.
- **Recommended Default — Re-Seeding vs. Listening History**: Running "Seed / Reset Elo Database" later will **preserve** existing listening telemetry (`PlayEvent` and `RankingSession` history) by default while resetting `elo` and `matchCount`, with an explicit toggle in the confirmation dialog if you want a full database wipe.
- **Recommended Default — Un-Tiered Modifier Tracks**: Tracks found in a modifier playlist (e.g., *Promote?* or *Historic Favorites*) that do not exist in any of Tiers 1–4 are skipped rather than auto-inserted into an arbitrary tier, and the post-seed summary reports how many modifier tracks were matched vs. skipped.

---

## 1. Overview & Core Concept

- **What It Does**: Transforms the app from a one-way playlist consistency checker into a continuous, closed-loop music curation system. The Auditor validates cumulative integrity and version duplicates, while the Elo engine tracks long-term taste, ingests listening sessions, facilitates rapid Beli-style pairwise rankings, and eventually sorts Tier 1 in place while surfacing neglected favorites.
- **Core Principle — Decoupling Taste from Momentum**:
  - **Taste Score (`elo`)**: Changes *only* from explicit user rankings (initial tier/modifier seeding in Phase 1, pairwise/drag-and-drop comparisons in Phase 2). It never decays automatically.
  - **Listening Telemetry (`playCount`, `lastPlayedAt`, dynamic `recentPlays`)**: Recorded purely from playback history without distorting underlying taste.
  - **Effective Sort Score (Phase 3)**: Computed dynamically on read (`elo + momentum boost − overplay penalty`) using tunable weights so changing preferences retroactively updates sort order without corrupting stored Elo scores.
- **Phased Execution Discipline**:
  - **Phase 0 (Baseline — see `docs/playlist-auditor-spec.md`)**: Complete Playlist Consistency Auditor, one-click fixes, Same-Recording Version Duplicates, WorkManager background execution, and Developer Cache Mode.
  - **Phase 1**: Upfront Room schema for all 4 phases, expanded OAuth scopes, 4-tab navigation, Elo Seeding engine, Rankings leaderboard, and SAF JSON Export/Import backup.
  - **Phase 2**: `/recently-played` ingestion, 45-minute session grouping, Sessions tab, Blended Beli-style pairwise comparison loop, optional drag-and-drop session ranker, dynamic chess K-factors.
  - **Phase 3**: Tunable Effective Sort Score weights, Tier movement suggestions, and LIS-based In-Place Tier 1 Auto-Sort preserving `added_at`.
  - **Phase 4**: Automated *Songs to Listen to More* sync and opt-in Android `NotificationListenerService` for passive on-device play tracking.

---

## 2. User Experience & Visual Design

### Key User Flows (Phase 1 & Roadmap Continuity)

1. **One-Time OAuth Scope Upgrade**:
   - Existing signed-in users whose saved token predates `user-read-recently-played` see a concise inline banner prompting a one-click reconnect so all Phases 1–4 scopes are authorized upfront.
2. **Elo Seeding Flow (Phase 1)**:
   - On first visit to **Rankings**, an empty state explains the tier baseline + modifier formula and offers a primary **"Seed Elo Database"** button. The same action lives in **Settings** as **"Seed / Reset Elo Database"** behind a confirmation dialog.
   - During seeding, a live progress stepper shows each playlist being loaded (Tiers 1–4 followed by the 5 modifier playlists), reusing **Developer Cache Mode** when enabled and honoring sequential pacing (`limit=50`, `150ms` between pages) plus instant stop on `QUOTA_EXCEEDED`.
   - Upon completion, a concise summary shows seeded track count, per-tier counts, total modifier boosts/penalties applied, and any cross-tier duplicate warnings.
3. **Rankings Leaderboard (Phase 1)**:
   - Instant client-side search across track title and artist, paired with a clean segmented Tier filter (`All`, `Tier 1`, `Tier 2`, `Tier 3`, `Tier 4`).
   - High-density tabular rows display: `#Rank`, 40×40 rounded album artwork, track title + artist, unboxed tier indicator, match/play metadata, and right-aligned Elo score (with subtle signed modifier delta like `+75` when non-zero).
4. **JSON Backup & Restore (Phase 1)**:
   - In **Settings**, **"Export DB to JSON"** writes a self-contained versioned backup (`schemaVersion: 1`) containing all tracks, Elo scores, play events, ranking sessions, comparison logs, and playlist/modifier IDs.
   - **"Import DB from JSON"** validates the file structure, previews record counts in a confirmation dialog, and restores atomically using Android Storage Access Framework (`ACTION_CREATE_DOCUMENT` / `ACTION_OPEN_DOCUMENT` for local & Google Drive).
5. **Sessions Tab (Phase 1 → Phase 2)**:
   - Present in navigation immediately so the 4-tab layout (**Audit**, **Sessions**, **Rankings**, **Settings**) is final from Day 1.
6. **Preserved Audit Experience**:
   - The full Consistency Auditor (missing/extra/duplicate fixes, Same-Recording Version Duplicates, partial-audit resilience, Developer Cache Mode) lives on the **Audit** tab (full spec in `docs/playlist-auditor-spec.md`).

### Visual Identity & Theme

- **Aesthetic Direction**: Refined dark studio utility—low-glare obsidian workspace with crisp emerald focus accents and dense, scannable music metadata.
- **Color Palette & Tokens**:
  - Background: `#0A0D0B`
  - Surface: `#131815` (hairline `rgba(255,255,255,0.08)` borders)
  - Elevated Surface: `#1A211D`
  - Primary Accent: `#1DB954` (Spotify emerald)
  - Foreground: `#F3F6F4` (primary) and `#97A49C` (secondary, WCAG AA)
  - Semantic Accents: `#F59E0B` (amber warnings / demote indicators), `#EF4444` (destructive reset / quota errors)
- **Typography & Hierarchy**:
  - Sans UI copy with crisp hierarchy; monospace `tabular-nums` for ranks, Elo scores, deltas, track counts, and timestamps.
  - **Zero-Pill Metadata**: Unboxed text labels separated by `·` rather than noisy pill badges; generous 44dp+ touch targets.

---

## 3. Key Product Decisions, Edge Cases & Spotify API Constraints

> [!WARNING]
> **Critical Spotify Web API Constraints Across Phases 1–4**

1. **Spotify `/recently-played` 50-Track Rolling Cap (Phase 2 & Phase 4)**
   - `GET /v1/me/player/recently-played?limit=50` only ever returns the **last 50 played tracks**, and `after`/`before` cursors are mutually exclusive.
   - *Mitigation*: Include `source` (`SPOTIFY_API` | `NOTIFICATION_LISTENER`) on `PlayEvent` upfront; run periodic Android WorkManager background syncs in Phase 2; add opt-in `NotificationListenerService` with `±45s` deduplication in Phase 4.

2. **API Rate Limits & Daily Quota During 9-Playlist Seeding (Phase 1)**
   - Route all seeding fetches through the paced Spotify API layer (`limit=50`, `150ms` delay, 3x auto-retry on transient `429`, immediate halt with reset clock time on `QUOTA_EXCEEDED`) and reuse **Developer Cache Mode**.

3. **Private/Shared Modifier Playlist Access (`rank todo`) (Phase 1)**
   - Sanitize all modifier URLs/IDs (`5eCVSJIrnIaH2IoaEHDf1w`), make all 5 editable in Settings, and warn per-playlist on `403`/`404` without aborting the seed.

4. **Preserving `added_at` During Tier 1 In-Place Reordering (Phase 3)**
   - Never pass `uris` to `PUT /v1/playlists/{id}/items` (which destroys `added_at`). Use `range_start`, `range_length`, `insert_before`, and chained `snapshot_id` with a **Longest Increasing Subsequence (LIS)** minimal-move algorithm. Track local files & duplicate URIs by `(index, uri)` pairs and pause safely on `409` or `429`.

5. **Dynamic `recentPlays` Instead of Stored `recentPlays30d` Column**
   - Compute `recentPlays` dynamically via indexed query over `PlayEvent(trackId, playedAt)` so tuning the Phase 3 recency window updates scores retroactively with zero migrations.

6. **Tier 1 Linear Elo Scale & Tie-Breaking**
   - For Tier 1 with $N$ tracks ($0$-indexed position $i$): if $N = 1$, base Elo $= 1800.0$; otherwise $\text{baseElo} = 1800.0 - \frac{i}{N - 1} \times 200.0$ (`1800` at #1 down to `1600` at #$N$). Store `tier1Position` for deterministic tie-breaking.

7. **Hybrid Phase 2 Pairwise Matchmaking (Blended In-Session + Library Anchors)**
   - *Problem*: A strict `|ΔElo| <= 150` cutoff applied only within a single session fails on diverse listening sessions (leaving zero pairs), while random lopsided pairs yield low information gain.
   - *Chosen 3-Tier Blended Queue Generator (5–8 Matchup Burst)*:
     1. **Close In-Session Pairs First**: Pair distinct tracks from the same session within `±150` Elo.
     2. **Nearby Library Anchors (Beli-Style)**: Pair freshly played session tracks—especially those without a close in-session peer—against anchor opponents from the full `TrackElo` library within `±150` Elo (preferring higher `matchCount` anchors and avoiding tracks compared in the last 7 days).
     3. **Progressive In-Session Window Widening (Fallback & Upset Calibration)**: If slots remain, widen the in-session window (`±250` → `±400` → any remaining distinct pair) so no session is ever excluded and genuine cross-tier upsets can surface.
   - *Dynamic Chess K-Factors*: `K = 40` (`< 10` matches), `K = 24` (`10–25` matches), `K = 16` (`> 25` matches), logging every vote to `ComparisonLog`.

---

## 4. Technical Architecture & Data Strategy

### Native Android System Architecture

```text
┌─────────────────────────────────────────────────────────────────────────┐
│                      SPOTIFY WEB API (2026 Schema)                      │
│  /v1/playlists/{id}/items (GET, POST, DELETE, PUT range_start)          │
│  /v1/me/tracks  ·  /v1/me/player/recently-played (Phase 2+)             │
└───────────────────────────────────┬─────────────────────────────────────┘
                                    │ Direct HTTPS + PKCE
                                    │ (spotifyranker://callback)
                                    ▼
┌─────────────────────────────────────────────────────────────────────────┐
│                ANDROID APP (Kotlin + Jetpack Compose)                   │
│                                                                         │
│  ┌───────────────────────────────────────────────────────────────────┐  │
│  │ Paced SpotifyApiClient + Local Playlist Cache (Developer Mode)    │  │
│  │ (limit=50, 150ms pacing, 429 Retry-After 3x / fail-fast QUOTA)    │  │
│  └───────────────────────────────┬───────────────────────────────────┘  │
│                                  ▼                                      │
│  ┌───────────────────────────────────────────────────────────────────┐  │
│  │                    Domain Engines (Phases 0–4)                    │  │
│  │  • PlaylistAuditor + VersionDuplicateDetector + AuditWorker (P0)  │  │
│  │  • EloSeedingEngine + RankerBackupManager SAF (P1)                │  │
│  │  • HistorySyncWorker + SessionGrouper + HybridMatchmaker (P2)     │  │
│  │  • EffectiveSortScore + TierSuggestions + LisReorderEngine (P3)   │  │
│  │  • ListenMoreSyncEngine + PlaybackNotificationListener (P4)       │  │
│  └───────────────────────────────┬───────────────────────────────────┘  │
│                                  ▼                                      │
│  ┌───────────────────────────────────────────────────────────────────┐  │
│  │                 Room SQLite Database (version = 1)                │  │
│  │    TrackElo  ·  PlayEvent  ·  RankingSession  ·  ComparisonLog    │  │
│  └───────────────────────────────┬───────────────────────────────────┘  │
│                                  ▼                                      │
│  ┌───────────────────────────────────────────────────────────────────┐  │
│  │                Compose Material 3 Bottom Navigation               │  │
│  │          [Audit]    [Sessions]    [Rankings]    [Settings]        │  │
│  └───────────────────────────────────────────────────────────────────┘  │
└─────────────────────────────────────────────────────────────────────────┘
```

### Upfront Room Database Schema (Phases 1–4 Zero-Migration Design)

```text
┌─────────────────────────────┐        ┌──────────────────────────────┐
│         TrackElo            │        │          PlayEvent           │
├─────────────────────────────┤        ├──────────────────────────────┤
│ PK trackId        : String  │◄──1:N──│ PK id             : Long     │
│    uri            : String  │        │ IX trackId        : String   │
│    title          : String  │        │ IX playedAt       : Long(ms) │
│    artist         : String  │        │ IX sessionId      : String?  │
│    albumArtUrl    : String? │        │    source         : String   │
│ IX currentTier    : Int(1-4)│        │    isRanked       : Boolean  │
│    tier1Position  : Int?    │        └──────────────┬───────────────┘
│ IX elo            : Double  │                       │ N:1
│    baseElo        : Double  │                       ▼
│    modifierDelta  : Double  │        ┌──────────────────────────────┐
│    matchCount     : Int     │        │        RankingSession        │
│    playCount      : Int     │        ├──────────────────────────────┤
│    lastPlayedAt   : Long?   │        │ PK sessionId      : String   │
│    updatedAt      : Long    │        │    startedAt      : Long(ms) │
└─────────────────────────────┘        │    endedAt        : Long(ms) │
                                       │ IX status         : String   │
┌─────────────────────────────┐        │    trackCount     : Int      │
│       ComparisonLog         │        │    comparisonsDone: Int      │
├─────────────────────────────┤        └──────────────────────────────┘
│ PK id             : Long    │
│ IX sessionId      : String? │        Settings / Config Store (Prefs + JSON)
│    winnerTrackId  : String  │        • Tier & Cumulative Playlist IDs
│    loserTrackId   : String  │        • 5 Modifier Playlist IDs (editable)
│    winnerEloDelta : Double  │        • Developer Cache Mode flag
│    loserEloDelta  : Double  │        • Phase 3 tunable weights & boundaries
│    kFactor        : Double  │          (w1, w2, recencyDays, tierCutoffs)
│    createdAt      : Long    │
└─────────────────────────────┘
```

### Unified OAuth PKCE Scopes (Upfront)
`playlist-read-private` · `playlist-read-collaborative` · `playlist-modify-public` · `playlist-modify-private` · `user-library-read` · `user-library-modify` · `user-read-recently-played`

### Elo Seeding Formula & Modifier Table (Phase 1)

| Source Playlist | Default Sanitized ID | Base / Additive Effect | Guard Rule |
| :--- | :--- | :--- | :--- |
| **Tier 1** | `3OuY5SBIb6QQUTUPE38rVw` | Linear `1800` (#1) → `1600` (last) | Highest tier wins if duplicated |
| **Tier 2** | `3snlbMRwf8QgHFyAhypHFb` | Base `1400` | — |
| **Tier 3** | `0eFhsfXXkBEprT6I8wsN9Q` | Base `1200` | — |
| **Tier 4** *(optional)* | *(configurable)* | Base `1000` | Skipped cleanly if blank |
| **Promote?** | `5HtJMjWoRFFidKAV1Pae3v` | `+75` Elo | Stacks additively |
| **rank todo** | `5eCVSJIrnIaH2IoaEHDf1w` | `+50` Elo | **Only if NOT in Tier 1** |
| **Historic Favorites** | `4hzcjVX5SKitewE9BFtVQ3` | `+40` Elo | **Only if NOT in Tier 1** |
| **Songs to Listen to More** | `4V7UtXvswVZ1MIrgZejAkk` | `+40` Elo | Stacks additively |
| **Demote?** | `3u4sAe45gV96WFOvZXPeSv` | `-75` Elo | Stacks additively |

### Phased Delivery Roadmap

| Phase | Scope & Verification Gate | Status |
| :--- | :--- | :--- |
| **Phase 0 (Baseline)** | Playlist Consistency Auditor, one-click fixes, Same-Recording Version Duplicates, paced 2026 API + `429`/`QUOTA_EXCEEDED` partial-audit resilience, WorkManager background execution, and Developer Cache Mode (`docs/playlist-auditor-spec.md`). | Prototyped (Reference Repo) |
| **Phase 1** | Room DB schema (all 4 tables upfront), OAuth scope upgrade, 4-tab navigation, Elo Seeding engine, Rankings leaderboard, and SAF JSON Export/Import backup (`schemaVersion: 1`). | Prototyped (Reference Repo) |
| **Phase 2** | `/recently-played` polling with `after` cursor, 45-min session grouping, periodic WorkManager sync, Sessions tab (`Rank`/`Dismiss`), **Blended Beli-style pairwise comparison loop** (close in-session `±150` + nearby library anchors `±150` + progressive widening `±250`/`±400`, capped 5–8 burst), optional drag-and-drop mode (3–7 tracks), dynamic chess K-factors (`40`/`24`/`16`). | Planned |
| **Phase 3** | Tunable Effective Sort Score (`elo`, `w1`, `w2`, recency window, Tier boundaries), Tier movement suggestions queue, LIS minimal-move In-Place Tier 1 Auto-Sort (`PUT /v1/playlists/{id}/items` with chained `snapshot_id`). | Planned |
| **Phase 4** | Automated *Songs to Listen to More* (`4V7UtXvswVZ1MIrgZejAkk`) smart queue sync for neglected high-Elo tracks; opt-in Android `NotificationListenerService` with `±45s` deduplication against `/recently-played`. | Planned |
