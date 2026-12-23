# Spotify Ranker — Unified 4-Phase Dynamic Elo & Playlist Management Plan

Evolve the existing **Spotify Playlist Auditor** into a dynamic Elo music ranking and playlist management system across **4 sequential phases**. This document works alongside `docs/playlist-auditor-spec.md` as the architectural blueprint for building the dedicated native Android (Kotlin + Jetpack Compose) app.

---

## User Review & Critical Decisions

> [!IMPORTANT]
> All confirmed design decisions and edge-case defaults are locked into this plan for the native Android implementation.

- **Confirmed — Target Platform Direction**: Dedicated native Android (Kotlin + Jetpack Compose) app using this plan alongside `docs/playlist-auditor-spec.md`.
- **Confirmed — Playlist Hierarchy**: Preserve the existing 4-tier hierarchy with **Liked Songs** as the 1–4 superset (Tiers 1–3 active by default, Tier 4 optional/configurable, Cumulative 1–2 and Cumulative 1–3 checked against Tiers 1+2 and 1+2+3, and no separate Cumulative 1–4 playlist ID).
- **Confirmed — Android OAuth Redirect URI**: Keep `spotifyranker://callback`.
- **Confirmed — Modifier Stacking**: During Elo seeding, all matching modifier playlists stack **additively** (while preserving the "NOT in Tier 1" guard on **rank todo** and **Historic Favorites**).
- **Confirmed — Phase 2 Pairwise Matchmaking (Hybrid Blend + 70/20/10 & Uncertainty/RD)**: Blend in-session pairs (with soft widening) and nearby library anchors enhanced with per-track `ratingDeviation` (RD) uncertainty and a 70/20/10 matchmaking mix.
- **Confirmed — Immediate Priority (Offline / Mock Dev Mode + `snapshot_id` Caching)**: Implement **Offline / Mock Dev Mode** and **`snapshot_id` caching** first (Phase 1A) so Phase 1 seeding, UI, and Room DB flows can be tested immediately with zero Spotify API calls while quota-blocked.
- **Confirmed — Phase 3 One-Click Tier Sync (Hysteresis + Batch Queue)**: Hysteresis buffer (`±30` Elo past boundary and `matchCount >= 5`) with a checkable batch queue atomically updating Tier and Cumulative playlists.
- **Confirmed — Phase 4 Generalization for Friends**: Single-Playlist Mode (with "Start Neutral at 1500 Elo" option) alongside opt-in Hierarchy Mode, keeping Client ID editable in Settings.
- **Recommended Defaults**: Duplicate tier resolution picks highest tier (lowest tier number) with a non-blocking warning linking to Audit; re-seeding preserves listening history by default; un-tiered modifier tracks are skipped and reported in the summary.

---

## Phased Delivery Roadmap

| Phase | Scope & Verification Gate | Status |
| :--- | :--- | :--- |
| **Phase 0 (Baseline)** | Playlist Consistency Auditor, one-click fixes, Same-Recording Version Duplicates, paced 2026 API + `429`/`QUOTA_EXCEEDED` partial-audit resilience, WorkManager background execution, and Developer Cache Mode. | Implemented |
| **Phase 1A (Immediate)** | **Offline / Mock Dev Mode** (deterministic mock 4-tier + cumulative + modifier dataset & frozen-DB lock) + **`snapshot_id` Caching** (`PlaylistSnapshot` Room table skipping unchanged playlists). | Implemented |
| **Phase 1B** | Upfront 5-table Room schema (`TrackElo` with `ratingDeviation`, `PlayEvent`, `RankingSession`, `ComparisonLog` with `isTie`, `PlaylistSnapshot`), OAuth scope upgrade, 4-tab navigation, Elo Seeding engine, Rankings leaderboard, and SAF JSON Export/Import backup (`schemaVersion: 1`). | Implemented |
| **Phase 2** | `/recently-played` polling with `after` cursor, 45-min session grouping, periodic WorkManager sync, Sessions tab (`Rank`/`Dismiss`), **Free-Play "Quick Compare" Mode**, **Blended Beli-style pairwise comparison loop** with **70/20/10 + RD matchmaking**, Card UX (**Tie**, **Skip**, **Undo**, **Open in Spotify**), optional drag-and-drop mode, dynamic chess K-factors (`40`/`24`/`16`). | Implemented |
| **Phase 3** | Tunable Effective Sort Score (`elo`, `w1`, `w2`, recency window, Tier boundaries), **One-Click Tier Sync** (**Hysteresis buffer** `±30` Elo & `matchCount >= 5` + checkable **Batch Queue**), LIS minimal-move In-Place Tier 1 Auto-Sort (`PUT /v1/playlists/{id}/items` with chained `snapshot_id`). | Implemented |
| **Phase 4** | Automated *Songs to Listen to More* (`4V7UtXvswVZ1MIrgZejAkk`) smart queue sync; opt-in Android `NotificationListenerService` with `±45s` deduplication; **Friend-Sharing Generalization** (Single-Playlist Mode + Neutral `1500` Elo seed + opt-in Hierarchy Mode). | Planned |
