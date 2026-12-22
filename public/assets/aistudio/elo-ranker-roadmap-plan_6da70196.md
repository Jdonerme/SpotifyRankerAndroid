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
- **Confirmed — Phase 2 Pairwise Matchmaking (Hybrid Blend + 70/20/10 & Uncertainty/RD)**: Do **not** treat $\pm 150$ Elo as a hard filter that drops diverse sessions. Instead, blend **in-session pairs (with a soft widening window)** and **nearby library anchors** from the full `TrackElo` database so every session yields 5–8 high-signal matchups regardless of Elo spread. Enhance this with a per-track **Rating Deviation (`ratingDeviation` / RD)** uncertainty score and a **70 / 20 / 10 matchmaking mix** (70% high-uncertainty local, 20% cross-cluster bridges, 10% stable anchors) to eliminate locally sorted, globally out-of-order streaks.
- **Confirmed — Immediate Priority (Offline / Mock Dev Mode + `snapshot_id` Caching)**: Implement **Offline / Mock Dev Mode** and **`snapshot_id` caching** first (Phase 1A) so Phase 1 seeding, UI, and Room DB flows can be tested immediately with zero Spotify API calls while quota-blocked.
- **Confirmed — Phase 3 One-Click Tier Sync (Hysteresis + Batch Queue)**: Tier promotion/demotion suggestions require a **hysteresis buffer** ($\pm 30$ Elo past the tier boundary and `matchCount` $\ge 5$) and execute via a **checkable batch queue** that atomically updates both Tier and affected Cumulative playlists.
- **Confirmed — Phase 4 Generalization for Friends**: Support a **Single-Playlist Mode** (with a "Start Neutral at `1500` Elo" option) alongside opt-in **Hierarchy Mode**, while keeping Client ID editable in Settings so friends can use their own Spotify Developer quota beyond Spotify's 5-user Personal-tier cap.
- **Recommended Default — Duplicate Tier Resolution During Seeding**: If a track currently appears in two Tier playlists (e.g., Tier 1 and Tier 2) before you run an audit cleanup, seeding assigns it to the **highest tier** (lowest tier number: Tier 1 beats Tier 2) and displays a non-blocking warning banner linking to the Audit tab.
- **Recommended Default — Re-Seeding vs. Listening History**: Running "Seed / Reset Elo Database" later will **preserve** existing listening telemetry (`PlayEvent` and `RankingSession` history) by default while resetting `elo`, `ratingDeviation`, and `matchCount`, with an explicit toggle in the confirmation dialog if you want a full database wipe.
- **Recommended Default — Un-Tiered Modifier Tracks**: Tracks found in a modifier playlist (e.g., *Promote?* or *Historic Favorites*) that do not exist in any of Tiers 1–4 are skipped rather than auto-inserted into an arbitrary tier, and the post-seed summary reports how many modifier tracks were matched vs. skipped.

---

## 1. Overview & Core Concept

- **What It Does**: Transforms the app from a one-way playlist consistency checker into a continuous, closed-loop music curation system. The Auditor validates cumulative integrity and version duplicates, while the Elo engine tracks long-term taste, ingests listening sessions, facilitates rapid Beli-style pairwise rankings (both session-based and free-play), executes one-click tier promotions/demotions, and eventually sorts Tier 1 in place while surfacing neglected favorites.
- **Core Principle — Decoupling Taste from Momentum**:
  - **Taste Score (`elo` + `ratingDeviation`)**: Changes *only* from explicit user rankings (initial tier/modifier seeding in Phase 1, pairwise/drag-and-drop comparisons in Phase 2). It never decays automatically.
  - **Listening Telemetry (`playCount`, `lastPlayedAt`, dynamic `recentPlays`)**: Recorded purely from playback history without distorting underlying taste.
  - **Effective Sort Score (Phase 3)**: Computed dynamically on read (`elo + momentum boost − overplay penalty`) using tunable weights so changing preferences retroactively updates sort order without corrupting stored Elo scores.
- **Phased Execution Discipline**:
  - **Phase 0 (Baseline — see `docs/playlist-auditor-spec.md`)**: Complete Playlist Consistency Auditor, one-click fixes, Same-Recording Version Duplicates, WorkManager background execution, and Developer Cache Mode.
  - **Phase 1A (Immediate — Unblock Quota)**: Offline / Mock Dev Mode (deterministic mock 4-tier + cumulative + modifier dataset & frozen local DB mode) and `snapshot_id` playlist caching.
  - **Phase 1B (Foundation)**: Upfront Room schema for all 4 phases (including `ratingDeviation` and `PlaylistSnapshot`), expanded OAuth scopes, 4-tab navigation, Elo Seeding engine, Rankings leaderboard, and SAF JSON Export/Import backup.
  - **Phase 2**: `/recently-played` ingestion, 45-minute session grouping, Sessions tab, **Free-Play "Quick Compare" Mode** (zero API calls), Blended Beli-style pairwise comparison loop with **70/20/10 + RD matchmaking** and Card UX polish (Tie, Skip, Undo, Open in Spotify), optional drag-and-drop session ranker, dynamic chess K-factors.
  - **Phase 3**: Tunable Effective Sort Score weights, **One-Click Tier Sync** (Hysteresis buffer + checkable Batch Queue updating Tier & Cumulative playlists atomically), and LIS-based In-Place Tier 1 Auto-Sort preserving `added_at`.
  - **Phase 4**: Automated *Songs to Listen to More* sync, opt-in Android `NotificationListenerService` for passive on-device play tracking, and **Friend-Sharing Generalization** (Single-Playlist Mode + Neutral `1500` Elo seed option).

---

## 2. User Experience & Visual Design

### Key User Flows (Phase 1 & Roadmap Continuity)

1. **One-Time OAuth Scope Upgrade**:
   - Existing signed-in users whose saved token predates `user-read-recently-played` see a concise inline banner prompting a one-click reconnect so all Phases 1–4 scopes are authorized upfront.
2. **Offline / Mock Dev Mode (Phase 1A — Immediate)**:
   - Toggle in **Settings** (with a persistent top indicator banner when active) that switches the data layer to a realistic local mock dataset (4 tiers, cumulative playlists with intentional discrepancies, and all 5 modifier playlists) or freezes the last synced Room DB.
   - Enables full end-to-end testing of Audits, Elo Seeding, Rankings search/filter, JSON Export/Import, and Phase 2 Beli cards with **zero Spotify API calls**.
3. **Elo Seeding Flow (Phase 1B)**:
   - On first visit to **Rankings**, an empty state explains the tier baseline + modifier formula and offers a primary **"Seed Elo Database"** button. The same action lives in **Settings** as **"Seed / Reset Elo Database"** behind a confirmation dialog.
   - During seeding, a live progress stepper shows each playlist being loaded (Tiers 1–4 followed by the 5 modifier playlists), checking `snapshot_id` cache and **Offline / Mock Dev Mode** first and honoring sequential pacing (`limit=50`, `150ms` between pages) plus instant stop on `QUOTA_EXCEEDED`.
   - Upon completion, a concise summary shows seeded track count, per-tier counts, total modifier boosts/penalties applied, and any cross-tier duplicate warnings.
4. **Rankings Leaderboard (Phase 1B)**:
   - Instant client-side search across track title and artist, paired with a clean segmented Tier filter (`All`, `Tier 1`, `Tier 2`, `Tier 3`, `Tier 4`).
   - High-density tabular rows display: `#Rank`, $40 \times 40$ rounded album artwork, track title + artist, unboxed tier indicator, match/uncertainty/play metadata, and right-aligned Elo score (with subtle signed modifier delta like `+75` when non-zero).
5. **JSON Backup & Restore (Phase 1B)**:
   - In **Settings**, **"Export DB to JSON"** writes a self-contained versioned backup (`schemaVersion: 1`) containing all tracks, Elo/RD scores, play events, ranking sessions, comparison logs, snapshot cache metadata, and playlist/modifier IDs.
   - **"Import DB from JSON"** validates the file structure, previews record counts in a confirmation dialog, and restores atomically using Android Storage Access Framework (`ACTION_CREATE_DOCUMENT` / `ACTION_OPEN_DOCUMENT` for local & Google Drive).
6. **Sessions & Quick Compare Tab (Phase 1 → Phase 2)**:
   - Present in navigation immediately so the 4-tab layout (**Audit**, **Sessions**, **Rankings**, **Settings**) is final from Day 1. In Phase 2, hosts both **Pending Listening Sessions** and a **"Quick Compare" (Free-Play)** launcher.
7. **Preserved Audit Experience**:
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
  - Sans UI copy with crisp hierarchy; monospace `tabular-nums` for ranks, Elo scores, RD values, deltas, track counts, and timestamps.
  - **Zero-Pill Metadata**: Unboxed text labels separated by `·` rather than noisy pill badges; generous 44dp+ touch targets.

---

## 3. Key Product Decisions, Edge Cases & Spotify API Constraints

> [!WARNING]
> **Critical Spotify Web API Constraints Across Phases 1–4**

1. **Spotify `/recently-played` 50-Track Rolling Cap (Phase 2 & Phase 4)**
   - `GET /v1/me/player/recently-played?limit=50` only ever returns the **last 50 played tracks**, and `after`/`before` cursors are mutually exclusive.
   - *Mitigation*: Include `source` (`SPOTIFY_API` | `NOTIFICATION_LISTENER`) on `PlayEvent` upfront; run periodic Android WorkManager background syncs in Phase 2; add opt-in `NotificationListenerService` with $\pm 45\text{s}$ deduplication in Phase 4.

2. **API Rate Limits & Daily Quota During 9-Playlist Seeding (Phase 1)**
   - Route all seeding fetches through the paced Spotify API layer (`limit=50`, `150ms` delay, 3x auto-retry on transient `429`, immediate halt with reset clock time on `QUOTA_EXCEEDED`), backed by **`snapshot_id` caching** and **Offline / Mock Dev Mode**.

3. **Private/Shared Modifier Playlist Access (`rank todo`) (Phase 1)**
   - Sanitize all modifier URLs/IDs (`5eCVSJIrnIaH2IoaEHDf1w`), make all 5 editable in Settings, and warn per-playlist on `403`/`404` without aborting the seed.

4. **Preserving `added_at` During Tier 1 In-Place Reordering (Phase 3)**
   - Never pass `uris` to `PUT /v1/playlists/{id}/items` (which destroys `added_at`). Use `range_start`, `range_length`, `insert_before`, and chained `snapshot_id` with a **Longest Increasing Subsequence (LIS)** minimal-move algorithm. Track local files & duplicate URIs by `(index, uri)` pairs and pause safely on `409` or `429`.

5. **Dynamic `recentPlays` Instead of Stored `recentPlays30d` Column**
   - Compute `recentPlays` dynamically via indexed query over `PlayEvent(trackId, playedAt)` so tuning the Phase 3 recency window updates scores retroactively with zero migrations.

6. **Tier 1 Linear Elo Scale & Tie-Breaking**
   - For Tier 1 with $N$ tracks ($0$-indexed position $i$): if $N = 1$, base Elo $= 1800.0$; otherwise $\text{baseElo} = 1800.0 - \frac{i}{N - 1} \times 200.0$ (`1800` at #1 down to `1600` at #$N$). Store `tier1Position` for deterministic tie-breaking.

7. **Hybrid Phase 2 Pairwise Matchmaking (Blended In-Session + Library Anchors + 70/20/10 & RD)**
   - *Problem*: A strict $|\Delta\text{Elo}| \le 150$ cutoff applied only within a single session fails on diverse listening sessions (leaving zero pairs), while pure nearest-neighbor pairing creates locally sorted clusters that are globally out-of-order ("streaks").
   - *Chosen 3-Tier Blended Queue Generator (5–8 Matchup Burst for Sessions + Unlimited Free-Play "Quick Compare")*:
     1. **Close In-Session Pairs First**: Pair distinct tracks from the same session within $\pm 150$ Elo.
     2. **Nearby Library Anchors (Beli-Style)**: Pair freshly played session tracks—especially those without a close in-session peer—against anchor opponents from the full `TrackElo` library within $\pm 150$ Elo (preferring higher `matchCount` / lower-RD anchors and avoiding tracks compared in the last 7 days).
     3. **Progressive In-Session Window Widening (Fallback & Upset Calibration)**: If slots remain, widen the in-session window ($\pm 250 \to \pm 400 \to$ any remaining distinct pair) so no session is ever excluded and genuine cross-tier upsets can surface.
   - *70 / 20 / 10 Global Mix & Uncertainty (`ratingDeviation` / RD)*: Store a Glicko-2-inspired `ratingDeviation` per track (starts at `200.0`, shrinks toward `45.0` as `matchCount` grows). For Free-Play ("Quick Compare") and library-anchor slots, draw **70% High-Uncertainty Local** (high-RD tracks vs. nearby Elo peers), **20% Cross-Cluster Bridges** ($\pm 200\text{–}400$ Elo across tier boundaries to break up streaks), and **10% Anchor Calibration** (against low-RD benchmark tracks).
   - *Card UX Polish*: Support **Win (`1.0`)**, **Tie (`0.5`)**, **Skip** (no Elo/RD change), **Undo Last** (reverts last `ComparisonLog` entry), and **Tap to Open in Spotify** (`spotify:track:{id}`).
   - *Dynamic Chess K-Factors*: `K = 40` ($< 10$ matches), `K = 24` ($10\text{–}25$ matches), `K = 16` ($> 25$ matches) (optionally scaled by RD), logging every vote to `ComparisonLog`.

8. **Quota Conservation via `snapshot_id` Caching (Phase 1A)**
   - Before paginating through any playlist's items, make a single lightweight `GET /v1/playlists/{id}?fields=snapshot_id` call.
   - Compare against `PlaylistSnapshot.snapshotId` in Room. If unchanged, skip item pagination completely and read from the local Room cache.

9. **One-Click Tier Sync with Hysteresis & Batch Queue (Phase 3)**
   - *Hysteresis Buffer*: Only suggest moving a track up/down a tier when its pure `elo` exceeds the tier boundary by at least $\pm 30$ Elo **and** `matchCount` $\ge 5$ (or `ratingDeviation` $\le 120$), preventing single-matchup ping-ponging.
   - *Atomic Batch Queue*: Present suggested promotions/demotions as a checkable list. Tapping **"Apply Selected Moves"** executes a paced batch that updates both the **Tier playlist** and all affected **Cumulative playlists** together, keeping the Auditor clean.

10. **Generalizing for Friends & Spotify's 5-User Personal Cap (Phase 4)**
    - Spotify's Personal tier caps a single Client ID at the owner + 5 allowlisted users sharing one quota.
    - *Mitigation*: Support **Single-Playlist Mode** (default for new users, with a choice of "Seed from playlist order" or "Start Neutral at `1500` Elo") alongside opt-in **Hierarchy Mode**, and keep the Spotify Client ID editable in Settings so friends can plug in their own Client ID if needed.

---

## 4. Technical Architecture & Data Strategy

### Native Android System Architecture

```text
┌─────────────────────────────────────────────────────────────────────────┐
│                      SPOTIFY WEB API (2026 Schema)                      │
│  /v1/playlists/{id}?fields=snapshot_id  ·  /v1/playlists/{id}/items     │
│  /v1/me/tracks  ·  /v1/me/player/recently-played (Phase 2+)             │
└───────────────────────────────────┬─────────────────────────────────────┘
                                    │ Direct HTTPS + PKCE
                                    │ (spotifyranker://callback)
                                    ▼
┌─────────────────────────────────────────────────────────────────────────┐
│                ANDROID APP (Kotlin + Jetpack Compose)                   │
│                                                                         │
│  ┌───────────────────────────────────────────────────────────────────┐  │
│  │ Paced SpotifyApiClient + snapshot_id Cache + Offline Mock Dev Mode│  │
│  │ (limit=50, 150ms pacing, 429 Retry-After 3x / fail-fast QUOTA)    │  │
│  └───────────────────────────────┬───────────────────────────────────┘  │
│                                  ▼                                      │
│  ┌───────────────────────────────────────────────────────────────────┐  │
│  │                    Domain Engines (Phases 0–4)                    │  │
│  │  • PlaylistAuditor + VersionDuplicateDetector + AuditWorker (P0)  │  │
│  │  • OfflineMockProvider + EloSeedingEngine + BackupManager (P1)    │  │
│  │  • HistorySyncWorker + SessionGrouper + 70/20/10 RD Matcher (P2)  │  │
│  │  • EffectiveSortScore + HysteresisBatchSync + LisReorder (P3)     │  │
│  │  • ListenMoreSync + NotificationListener + SingleListMode (P4)    │  │
│  └───────────────────────────────┬───────────────────────────────────┘  │
│                                  ▼                                      │
│  ┌───────────────────────────────────────────────────────────────────┐  │
│  │                 Room SQLite Database (version = 1)                │  │
│  │  TrackElo · PlayEvent · RankingSession · ComparisonLog · Snapshot │  │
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
│    ratingDeviation: Double  │                       ▼
│    baseElo        : Double  │        ┌──────────────────────────────┐
│    modifierDelta  : Double  │        │        RankingSession        │
│    matchCount     : Int     │        ├──────────────────────────────┤
│    playCount      : Int     │        │ PK sessionId      : String   │
│    lastPlayedAt   : Long?   │        │    startedAt      : Long(ms) │
│    updatedAt      : Long    │        │    endedAt        : Long(ms) │
└─────────────────────────────┘        │ IX status         : String   │
                                       │    trackCount     : Int      │
┌─────────────────────────────┐        │    comparisonsDone: Int      │
│       ComparisonLog         │        └──────────────────────────────┘
├─────────────────────────────┤
│ PK id             : Long    │        ┌──────────────────────────────┐
│ IX sessionId      : String? │        │      PlaylistSnapshot        │
│    winnerTrackId  : String  │        ├──────────────────────────────┤
│    loserTrackId   : String  │        │ PK playlistId     : String   │
│    isTie          : Boolean │        │    snapshotId     : String   │
│    winnerEloDelta : Double  │        │    trackCount     : Int      │
│    loserEloDelta  : Double  │        │    cachedJson     : String   │
│    kFactor        : Double  │        │    cachedAt       : Long(ms) │
│    createdAt      : Long    │        └──────────────────────────────┘
└─────────────────────────────┘
                                       Settings / Config Store (Prefs + JSON)
                                       • App Mode: Hierarchy vs. Single-Playlist
                                       • Offline / Mock Dev Mode flag
                                       • Tier & Cumulative Playlist IDs
                                       • 5 Modifier Playlist IDs (editable)
                                       • Developer Cache Mode flag
                                       • Phase 3 tunable weights, boundaries
                                         & hysteresis (w1, w2, recencyDays,
                                         tierCutoffs, hysteresisBuffer)
```

### Unified OAuth PKCE Scopes (Upfront)
`playlist-read-private` · `playlist-read-collaborative` · `playlist-modify-public` · `playlist-modify-private` · `user-library-read` · `user-library-modify` · `user-read-recently-played`

### Elo Seeding Formula & Modifier Table (Phase 1)

| Source Playlist | Default Sanitized ID | Base / Additive Effect | Guard Rule |
| :--- | :--- | :--- | :--- |
| **Tier 1** | `3OuY5SBIb6QQUTUPE38rVw` | Linear `1800` (#1) $\to$ `1600` (last) | Highest tier wins if duplicated |
| **Tier 2** | `3snlbMRwf8QgHFyAhypHFb` | Base `1400` | — |
| **Tier 3** | `0eFhsfXXkBEprT6I8wsN9Q` | Base `1200` | — |
| **Tier 4** *(optional)* | *(configurable)* | Base `1000` | Skipped cleanly if blank |
| **Promote?** | `5HtJMjWoRFFidKAV1Pae3v` | `+75` Elo | Stacks additively |
| **rank todo** | `5eCVSJIrnIaH2IoaEHDf1w` | `+50` Elo | **Only if NOT in Tier 1** |
| **Historic Favorites** | `4hzcjVX5SKitewE9BFtVQ3` | `+40` Elo | **Only if NOT in Tier 1** |
| **Songs to Listen to More** | `4V7UtXvswVZ1MIrgZejAkk` | `+40` Elo | Stacks additively |
| **Demote?** | `3u4sAe45gV96WFOvZXPeSv` | `-75` Elo | Stacks additively |

*Note: All seeded tracks initialize with `ratingDeviation = 200.0` (high uncertainty) and `matchCount = 0`.*

### Phased Delivery Roadmap

| Phase | Scope & Verification Gate | Status |
| :--- | :--- | :--- |
| **Phase 0 (Baseline)** | Playlist Consistency Auditor, one-click fixes, Same-Recording Version Duplicates, paced 2026 API + `429`/`QUOTA_EXCEEDED` partial-audit resilience, WorkManager background execution, and Developer Cache Mode (`docs/playlist-auditor-spec.md`). | Prototyped (Reference Repo) |
| **Phase 1A (Immediate)** | **Offline / Mock Dev Mode** (mock 4-tier + cumulative + modifier dataset & frozen-DB mode) + **`snapshot_id` Caching** (`PlaylistSnapshot` table skipping unchanged playlists). | **Next Up (Unblocks Quota)** |
| **Phase 1B** | Room DB schema (all 5 tables upfront, including `ratingDeviation` & `isTie`), OAuth scope upgrade, 4-tab navigation, Elo Seeding engine, Rankings leaderboard, and SAF JSON Export/Import backup (`schemaVersion: 1`). | Prototyped (Reference Repo) |
| **Phase 2** | `/recently-played` polling with `after` cursor, 45-min session grouping, periodic WorkManager sync, Sessions tab (`Rank`/`Dismiss`), **Free-Play "Quick Compare" Mode** (zero API calls), **Blended Beli-style pairwise comparison loop** (close in-session $\pm 150$ + nearby library anchors $\pm 150$ + progressive widening $\pm 250$/$\pm 400$, capped 5–8 burst) enhanced with **70/20/10 + RD matchmaking**, Card UX (**Tie**, **Skip**, **Undo**, **Open in Spotify**), optional drag-and-drop mode (3–7 tracks), dynamic chess K-factors (`40`/`24`/`16`). | Planned |
| **Phase 3** | Tunable Effective Sort Score (`elo`, `w1`, `w2`, recency window, Tier boundaries), **One-Click Tier Sync** (**Hysteresis buffer** $\pm 30$ Elo & `matchCount` $\ge 5$ + checkable **Batch Queue** updating Tier & Cumulative playlists atomically), LIS minimal-move In-Place Tier 1 Auto-Sort (`PUT /v1/playlists/{id}/items` with chained `snapshot_id`). | Planned |
| **Phase 4** | Automated *Songs to Listen to More* (`4V7UtXvswVZ1MIrgZejAkk`) smart queue sync for neglected high-Elo tracks; opt-in Android `NotificationListenerService` with $\pm 45\text{s}$ deduplication against `/recently-played`; **Friend-Sharing Generalization** (Single-Playlist Mode with Neutral `1500` Elo seed option + opt-in Hierarchy Mode). | Planned |