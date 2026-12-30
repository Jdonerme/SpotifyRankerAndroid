package com.example.domain.guide

import com.example.data.db.TrackEloEntity
import com.example.data.store.EffectiveRotationConfig
import com.example.data.store.ListenMoreConfig
import com.example.data.store.Phase3TuningConfig
import com.example.domain.EloMath
import com.example.domain.ListeningHistorySyncer
import com.example.domain.PairwiseMatchmaker
import com.example.domain.TrackFormCalculator
import kotlin.math.roundToInt

enum class GuideCategory(val label: String) {
    GETTING_STARTED("Getting Started"),
    RANKING_ELO("Ranking & Elo"),
    AUDIT_ALBUMS("Audit & Albums"),
    SUGGESTIONS("Suggestions"),
    SETTINGS_REFERENCE("Settings"),
    WORKFLOWS("Workflows"),
}

/**
 * Compile-time-safe topic identifiers for the Anki-inspired in-app documentation.
 * Every inline `(?)` help button references a [GuideTopicId] directly so documentation links
 * never break and new features stay easy to document in one place.
 */
enum class GuideTopicId {
    TIERS_AND_MODES,
    GETTING_STARTED_IMPORT,
    ELO_AND_RD,
    SESSION_RANKING,
    QUICK_COMPARE_AND_BINARY_SEARCH,
    EFFECTIVE_SORT_AND_FATIGUE,
    TIER_MOVES_AND_SUGGESTIONS,
    AUDIT_ENGINE,
    CUMULATIVE_AUTO_POPULATE,
    SINGLE_TO_ALBUM_UPGRADE,
    MODIFIER_PLAYLISTS,
    SYNC_CACHE_AND_BACKUP,
    WORKFLOW_NEW_USER_FIRST_WEEK,
    WORKFLOW_WEEKLY_MAINTENANCE,
}

data class GuideExample(
    val title: String,
    val body: String,
)

data class GuideTopic(
    val id: GuideTopicId,
    val category: GuideCategory,
    val title: String,
    val shortSummary: String,
    val whatItDoes: String,
    val whyUseIt: String,
    val examples: List<GuideExample>,
    val liveDefaultSummary: String? = null,
    val keywords: List<String> = emptyList(),
)

/**
 * Single source of truth for all in-app documentation and contextual `(?)` help sheets.
 * Pulls live defaults directly from domain & config constants so numeric references never drift.
 */
object GuideRegistry {

    private val defaultP3 = Phase3TuningConfig()
    private val defaultLm = ListenMoreConfig()
    private val defaultRot = EffectiveRotationConfig()

    val allTopics: List<GuideTopic> = listOf(
        GuideTopic(
            id = GuideTopicId.TIERS_AND_MODES,
            category = GuideCategory.GETTING_STARTED,
            title = "Choosing 1 Playlist vs. 2–4 Tiers",
            shortSummary = "Start simple with one ranked playlist or organize your library into up to 4 tiers.",
            whatItDoes = "You can run the app in Single-Playlist Mode (1 Tier) to rank a single collection on one continuous Elo ladder, or use 2–4 Tiers to group songs by quality (for example: Tier 1 All-Time Favorites, Tier 2 Great, Tier 3 Good, Tier 4 Archive). You can change your tier count later in Settings at any time.",
            whyUseIt = "Pick 1 Playlist if you only maintain one favorite playlist and want the simplest setup with zero tier-management overhead. Pick 2–4 Tiers if you have hundreds or thousands of liked songs and want Spotify playlists that cleanly separate your top bangers from casual rotation—plus automatic Tier Move suggestions as songs rise or cool off.",
            examples = listOf(
                GuideExample(
                    title = "1-Playlist Setup (Fastest Start)",
                    body = "Import your Liked Songs into one playlist. Every song starts at 1500 Elo (or linearly spaced by playlist order) and climbs or falls on one unified leaderboard.",
                ),
                GuideExample(
                    title = "4-Tier Hierarchy (Power User)",
                    body = "Tier 1 holds your ~150 all-time favorites (ordered by Pure Elo), Tier 2 holds strong rotation tracks, Tier 3 holds solid keepers, and Tier 4 holds deep cuts. Optional cumulative playlists (Tiers 1–2 and 1–3) let you shuffle broader subsets easily.",
                ),
            ),
            liveDefaultSummary = "Default: 4 tiers · Cutoffs T1 ${defaultP3.tier1Boundary.roundToInt()} / T2 ${defaultP3.tier2Boundary.roundToInt()} / T3 ${defaultP3.tier3Boundary.roundToInt()} Elo",
            keywords = listOf("tier", "single playlist", "hierarchy", "mode", "setup", "start"),
        ),
        GuideTopic(
            id = GuideTopicId.GETTING_STARTED_IMPORT,
            category = GuideCategory.GETTING_STARTED,
            title = "Starting from Liked Songs or an Existing Playlist",
            shortSummary = "How the guided setup imports your collection and seeds initial Elo ratings.",
            whatItDoes = "You don't need pre-built tier playlists to begin. The Guided Setup Wizard can create fresh Spotify playlists for your chosen tiers, import tracks from your Liked Songs or any existing playlist into the starting tier you pick, and seed your local Elo database right away.",
            whyUseIt = "Dropping an unsorted collection into a middle tier (like Tier 2 in a 3- or 4-tier setup) gives every song room to move in both directions—standout favorites naturally climb toward Tier 1 while weaker tracks drift down toward Tier 3 or 4 without needing to manually sort hundreds of songs first.",
            examples = listOf(
                GuideExample(
                    title = "Starting with 400 Liked Songs in a 3-Tier Setup",
                    body = "Create 3 playlists (Tier 1, Tier 2, Tier 3), import all 400 Liked Songs into Tier 2 (1400 Elo, RD 200), and leave Tier 1 & Tier 3 empty. After a week of listening sessions and Quick Compare, your best songs cross 1630+ Elo and appear in Suggestions → Tier Moves ready to promote to Tier 1.",
                ),
                GuideExample(
                    title = "Already Have Tier Playlists?",
                    body = "Switch each tier slot in the wizard to 'Link Existing' and paste your Spotify playlist link or ID. Existing songs are never overwritten—the app only reads them to seed your local ratings.",
                ),
            ),
            liveDefaultSummary = "Initial RD: ${TrackEloEntity.DEFAULT_RATING_DEVIATION.roundToInt()} (Tiers 2–4) · ${com.example.domain.EloSeedingEngine.TIER_1_SEEDED_RD.roundToInt()} (pre-ordered Tier 1) · Min RD ${TrackEloEntity.MIN_RATING_DEVIATION.roundToInt()}",
            keywords = listOf("import", "liked songs", "seed", "wizard", "starting tier", "local files", "onboarding"),
        ),
        GuideTopic(
            id = GuideTopicId.ELO_AND_RD,
            category = GuideCategory.RANKING_ELO,
            title = "Pure Elo, Rating Deviation (RD) & Momentum",
            shortSummary = "How head-to-head ratings stabilize and stay responsive as your taste evolves.",
            whatItDoes = "Every song has a Pure Elo score (your true ranking) and a Rating Deviation (RD) measuring how confident the app is in that score. New songs start with high RD so they move quickly into place; as they complete more matchups, RD shrinks toward ${TrackEloEntity.MIN_RATING_DEVIATION.roundToInt()} and ratings stabilize. If a song sits unranked for months, RD gently drifts back up so evolving tastes stay flexible.",
            whyUseIt = "Unlike fixed 1–10 star ratings, Elo only asks you one easy question at a time: 'Which of these two songs do I prefer?' Asymmetric upset protection lets sleeper songs climb fast when they beat veterans, while softening unfair drops if a favorite loses to a brand-new uncalibrated song.",
            examples = listOf(
                GuideExample(
                    title = "Early Song vs. Calibrated Veteran",
                    body = "A brand-new song (0 matches, RD 200, K=${EloMath.K_EARLY.roundToInt()}) beats a veteran (30 matches, RD 45, K=${EloMath.K_STABLE.roundToInt()}). The new song jumps up quickly, while the veteran's loss is dampened by ${(TrackFormCalculator.MIN_OPPONENT_RELIABILITY * 100).roundToInt()}% reliability until the challenger has ${TrackFormCalculator.UNCALIBRATED_OPPONENT_MATCHES}+ matches.",
                ),
                GuideExample(
                    title = "Recent Form, Momentum & Streak-Paused RD",
                    body = "Form tracks your net wins minus losses across the last ${TrackFormCalculator.RECENT_FORM_WINDOW} real matchups (excluding manual drag placements and Binary Search). A song on a genuine streak earns up to ${TrackFormCalculator.MAX_MOMENTUM_MULTIPLIER}x same-direction momentum, and once it hits a Rising/Cooling streak (net ±${EloMath.STREAK_RD_PAUSE_THRESHOLD}+) against peers or upsets, its RD pauses shrinking until mixed results, a tie, or expected mismatches bracket its true spot.",
                ),
            ),
            liveDefaultSummary = "K-factor: ${EloMath.K_EARLY.roundToInt()} / ${EloMath.K_MATURE.roundToInt()} / ${EloMath.K_STABLE.roundToInt()} · Form window: last ${TrackFormCalculator.RECENT_FORM_WINDOW} matches · Streak RD pause at net ±${EloMath.STREAK_RD_PAUSE_THRESHOLD}",
            keywords = listOf("elo", "rd", "rating deviation", "momentum", "recent form", "rising", "cooling", "upset", "k-factor", "streak"),
        ),
        GuideTopic(
            id = GuideTopicId.SESSION_RANKING,
            category = GuideCategory.RANKING_ELO,
            title = "Listening Sessions: Card Mode vs. Order Session",
            shortSummary = "Rank the exact songs you just listened to, with configurable batch sizes and anchors.",
            whatItDoes = "As you listen on Spotify, the app groups recent plays into Listening Sessions up to your configured batch size limit (default ${ListeningHistorySyncer.MAX_BATCH_TRACKS} songs, adjustable from 10–100 in Settings → Ranking & Tier Sync Tuning). Longer stretches automatically split into multiple batches, while short sessions coalesce together. Rank any session with Card Mode (1v1 matchups mixing session songs with nearby library anchors) or Order Session (drag tracks from favorite to least favorite), with optional Read-Only Reference Anchors.",
            whyUseIt = "Lower the batch size limit (for example, 20) if you prefer quick 2-minute card bursts after long commutes, or raise it (for example, 50) to rank an entire album or long playlist run in one session. Card Mode gives effortless taps with automatic cross-library calibration—especially on tightly clustered sessions—while Order Session gives holistic control over 3–7 song runs or post-card refinements.",
            examples = listOf(
                GuideExample(
                    title = "All-Low-Elo Album You Ended Up Loving",
                    body = "Turn on '1 Anchor' or '2 Anchors' under Settings → Session Ordering Anchors. In Order Session, 1–2 locked library songs appear with a blue Anchor badge. Drag all your great new album tracks above the anchor: every album track rises together while the anchor's own Elo, matches, and form stay completely unchanged.",
                ),
                GuideExample(
                    title = "Post-Card Finalization & Reopening Past Sessions",
                    body = "After finishing a Session Burst or reopening any past session from Session History, 'Order Session List' starts in that specific session's saved order (or its card-vote ranking)—not just today's global Pure Elo. Unchanged pairs generate zero updates, pairs that already agree with session votes are skipped (no double-counting), and any newly reversed pair applies a gentle 0.5x correction.",
                ),
            ),
            liveDefaultSummary = "Default batch cap: ${ListeningHistorySyncer.MAX_BATCH_TRACKS} tracks (configurable 10–100) · Burst: ${PairwiseMatchmaker.MIN_SESSION_BURST_COMPARISONS}–cap cards · Cluster threshold: ≤ ${PairwiseMatchmaker.CLUSTERED_SESSION_STD_DEV_ELO.roundToInt()} Elo std dev",
            keywords = listOf("session", "card mode", "burst", "order session", "anchor", "reference", "cluster", "reorder", "batch", "batch size", "limit", "history", "saved order"),
        ),
        GuideTopic(
            id = GuideTopicId.QUICK_COMPARE_AND_BINARY_SEARCH,
            category = GuideCategory.RANKING_ELO,
            title = "Quick Compare & Binary Search Placement",
            shortSummary = "Unlimited zero-API matchups for spare moments, plus rapid placement for single songs.",
            whatItDoes = "Quick Compare serves endless local 1v1 matchups (0 Spotify API calls) using a 70/20/10 mix: 70% high-uncertainty close matchups, 20% cross-cluster bridges, and 10% local anchor checks. Binary Search lets you tap any song on the Leaderboard and place it precisely in ~6–10 comparisons without affecting its benchmark opponents' ratings.",
            whyUseIt = "Use Quick Compare whenever you have 2 minutes to sharpen your overall leaderboard or focus on a specific tier. Use Binary Search right after adding a brand-new favorite song when you want it placed near its exact rank immediately instead of waiting for dozens of random matchups.",
            examples = listOf(
                GuideExample(
                    title = "Placing a Brand-New Favorite in 60 Seconds",
                    body = "Open Leaderboard → tap the new song → tap 'Rank This Song (Binary Search)'. Vote against ~7 benchmark songs narrowing the range from broad to exact; the app places the track at the precise midpoint without disturbing your benchmarks.",
                ),
            ),
            liveDefaultSummary = "Quick Compare mix: 70% local / 20% bridge / 10% anchor · ${PairwiseMatchmaker.TRACK_COOLDOWN_COMPARISONS}-match cooldown",
            keywords = listOf("quick compare", "binary search", "placement", "free play", "benchmark", "tie"),
        ),
        GuideTopic(
            id = GuideTopicId.EFFECTIVE_SORT_AND_FATIGUE,
            category = GuideCategory.RANKING_ELO,
            title = "Effective Sort Score & Ear-Fatigue Shield",
            shortSummary = "Highlight what you're loving right now while protecting overplayed classics from burnout.",
            whatItDoes = "Effective Sort Score adds an uncapped, time-decayed Recent Play Boost on top of Pure Elo so your currently replayed tracks bubble toward the top of Effective Rotation without ever altering their Pure Elo. Independently, the Ear-Fatigue Shield reduces negative Elo losses when you're temporarily burnt out on a heavily replayed song.",
            whyUseIt = "Everyone gets tired of a song after playing it 10 times in a month—without Ear-Fatigue Protection, losing a matchup during burnout could unfairly tank an all-time favorite. Meanwhile, Effective Sort lets you generate a fresh 'Hot Rotation' playlist reflecting both quality and current obsession.",
            examples = listOf(
                GuideExample(
                    title = "Ear-Fatigue Shield in Action",
                    body = "With defaults (${defaultP3.overplayLossShieldPct.roundToInt()}% shield after ${defaultP3.overplayThresholdPlays} plays in ${defaultP3.earFatigueWindowDays} days), if an overplayed favorite loses a matchup that would normally cost −14 Elo, the loss is cushioned to −7 Elo—while wins still earn 100%.",
                ),
                GuideExample(
                    title = "Pure Elo vs. Effective Sort",
                    body = "A 1750-Elo song played 15 times this month might show ~1792 Effective Score (+42 boost). Toggle 'Effective' on the Leaderboard or sync Suggestions → Effective Rotation to listen to your current peak rotation.",
                ),
            ),
            liveDefaultSummary = "Defaults: Boost weight ${defaultP3.momentumWeightW1.roundToInt()} (${defaultP3.recentBoostWindowDays}d, ${defaultP3.timeDecayRatio.roundToInt()}x decay) · Shield ${defaultP3.overplayLossShieldPct.roundToInt()}% after ${defaultP3.overplayThresholdPlays} plays in ${defaultP3.earFatigueWindowDays}d",
            keywords = listOf("effective", "boost", "ear fatigue", "overplay", "shield", "time decay", "rotation", "burnout"),
        ),
        GuideTopic(
            id = GuideTopicId.TIER_MOVES_AND_SUGGESTIONS,
            category = GuideCategory.SUGGESTIONS,
            title = "Suggestions: Tier Moves, Listen More & Favorites",
            shortSummary = "Turn your Elo ratings into concrete Spotify playlist updates and rediscovery queues.",
            whatItDoes = "The Suggestions tab gathers actionable recommendations from your ratings: Tier Moves (songs that crossed a tier cutoff by more than the anti-flip-flop buffer), Effective Rotation (your top N songs by Effective Score), Listen More (high-Elo songs you haven't played recently), and Favorite Albums & Artists.",
            whyUseIt = "Instead of moving songs between tier playlists by hand, wait for songs to accumulate enough matches and cross the hysteresis buffer—then approve promotions or demotions in one tap. Use Listen More to rescue forgotten gems you rated highly months ago.",
            examples = listOf(
                GuideExample(
                    title = "Anti-Flip-Flop Hysteresis Buffer",
                    body = "With a ${defaultP3.tier1Boundary.roundToInt()} Tier 1 cutoff and ±${defaultP3.hysteresisBufferElo.roundToInt()} Elo buffer, a Tier 2 song is suggested for promotion at ${(defaultP3.tier1Boundary + defaultP3.hysteresisBufferElo).roundToInt()}+ Elo (after ≥ ${defaultP3.minMatchesForTierMove} matches), and a Tier 1 song isn't suggested for demotion until it drops below ${(defaultP3.tier1Boundary - defaultP3.hysteresisBufferElo).roundToInt()} Elo.",
                ),
                GuideExample(
                    title = "Listen More Graduation",
                    body = "Tracks above ${defaultLm.minEloThreshold.roundToInt()} Elo with no plays in ${defaultLm.neglectedDays} days enter your Listen More queue (size ${defaultLm.targetQueueSize}) and automatically graduate out once you play them ${defaultLm.graduateAfterPlays} times.",
                ),
            ),
            liveDefaultSummary = "Tier Move: ≥ ${defaultP3.minMatchesForTierMove} matches & ±${defaultP3.hysteresisBufferElo.roundToInt()} Elo buffer · Rotation Top ${defaultRot.topN}",
            keywords = listOf("suggestions", "tier moves", "promote", "demote", "hysteresis", "listen more", "effective rotation", "favorites", "albums", "artists"),
        ),
        GuideTopic(
            id = GuideTopicId.AUDIT_ENGINE,
            category = GuideCategory.AUDIT_ALBUMS,
            title = "Playlist Audit & Fast Tier-Only Scope",
            shortSummary = "Detect cross-tier duplicates, missing songs, unliked tracks, and local-file mirrors.",
            whatItDoes = "Audit compares your Spotify tier playlists, optional cumulative playlists, and Liked Songs to flag inconsistencies: songs appearing in multiple tiers, duplicate versions (remasters, deluxe editions, or local-file replacements), songs missing from Liked Songs, and drift between tiers and cumulative playlists. All fixes can be reviewed and applied safely.",
            whyUseIt = "Choose 'Tiers Only' (quick scope chip next to Run Audit) when you just added songs to a tier playlist and want a fast, low-API-call check without scanning huge cumulative playlists. Choose 'Full Audit' periodically when you also want to verify cumulative playlists and Liked Songs.",
            examples = listOf(
                GuideExample(
                    title = "Local File vs. Streaming Duplicate Handling",
                    body = "If you previously added a local MP3 for an unavailable song and Spotify later restored the streaming track, Audit matches them by artist + title, keeps and ranks the streaming version, and flags the redundant local file cleanly.",
                ),
                GuideExample(
                    title = "Reviewing Fixes Safely",
                    body = "Every audit issue shows a one-tap fix button. Turn on Bulk Stage (right in Audit or in Settings) to queue fixes locally so you can review, undo, and commit them to Spotify in batches—and removing duplicates automatically cleans up Cumulative and other linked playlists too.",
                ),
            ),
            liveDefaultSummary = "Scopes: Full Audit or Fast Tiers-Only · Automatically syncs local playlist cache on remote changes",
            keywords = listOf("audit", "duplicates", "tiers only", "fast", "liked songs", "local file", "cleanup", "missing"),
        ),
        GuideTopic(
            id = GuideTopicId.CUMULATIVE_AUTO_POPULATE,
            category = GuideCategory.AUDIT_ALBUMS,
            title = "Auto-Populating Cumulative Playlists",
            shortSummary = "Build and sync Tiers 1–2 and Tiers 1–3 playlists automatically from your tiers.",
            whatItDoes = "If you use 3 or 4 tiers, Cumulative Playlists combine Tiers 1+2 (or Tiers 1+2+3) so you can shuffle your broader favorites without managing duplicates by hand. In Audit, tapping 'Auto-Populate Cumulative' treats your tier playlists as the single source of truth—even creating brand-new Spotify cumulative playlists and saving their IDs if you left those fields blank.",
            whyUseIt = "Keeping cumulative playlists updated manually is tedious and error-prone. Leaving them blank during initial setup and generating them whenever you want via Audit keeps your day-to-day workflow fast while giving you effortless combined shuffle playlists.",
            examples = listOf(
                GuideExample(
                    title = "One-Tap Cumulative Creation",
                    body = "Leave Tiers 1–2 and Tiers 1–3 blank in Settings. Later, open Audit → tap 'Auto-Populate Cumulative'. The app creates the missing Spotify playlists, adds every song from Tiers 1–2 / 1–3, saves the links into Settings, and lists any local files that Spotify's API requires adding on desktop.",
                ),
            ),
            liveDefaultSummary = "Source of truth: Tier playlists · Local files listed in report for desktop hand-off",
            keywords = listOf("cumulative", "auto populate", "tiers 1-2", "tiers 1-3", "generate playlist", "combined"),
        ),
        GuideTopic(
            id = GuideTopicId.SINGLE_TO_ALBUM_UPGRADE,
            category = GuideCategory.AUDIT_ALBUMS,
            title = "Single-to-Album Upgrade",
            shortSummary = "Find album releases of standalone singles and swap them cleanly across every playlist.",
            whatItDoes = "When an artist releases a single ahead of an album, Spotify often gives the single and the album track different IDs. Single-to-Album Upgrade scans your library for standalone singles, searches Spotify for matching full-album versions, and lets you swap a track across every tier playlist, cumulative playlist, modifier playlist, and Liked Songs—while transferring all Elo, RD, play history, and comparison logs to the album track.",
            whyUseIt = "Swapping singles to album versions keeps your artwork, album-level play counts, and Favorite Albums rankings accurate (since Favorite Albums groups songs by album ID) without losing a single matchup of Elo history.",
            examples = listOf(
                GuideExample(
                    title = "Swapping a Pre-Release Single",
                    body = "Open Audit → Single-to-Album Upgrade → Scan Library. When a confident album match appears, tap 'Swap'. The app adds the album version to every configured playlist that held the single, removes the old single, updates Liked Songs, refreshes your local cache, and migrates the song's Elo seamlessly.",
                ),
            ),
            liveDefaultSummary = "Migrates Elo, RD, match count, play events & comparison logs across all configured playlists",
            keywords = listOf("single", "album", "upgrade", "swap", "artwork", "migrate", "version"),
        ),
        GuideTopic(
            id = GuideTopicId.MODIFIER_PLAYLISTS,
            category = GuideCategory.SETTINGS_REFERENCE,
            title = "Elo Modifier Playlists (Optional)",
            shortSummary = "Apply reusable Elo nudges from playlists like Promote, Demote, or Historic Favorites.",
            whatItDoes = "Modifier rules let you link optional Spotify playlists (such as 'Promote Soon', 'Demote', or 'Historic Favorites') with a custom positive or negative Elo delta. Running a modifier rule applies that Elo adjustment to matching songs in your local database.",
            whyUseIt = "Great when you notice a song while driving or listening in Spotify's app and want to drop it into a quick 'Promote' or 'Demote' playlist to nudge its rating later—without opening the ranker right away.",
            examples = listOf(
                GuideExample(
                    title = "Using a 'Promote' Playlist While Commuting",
                    body = "Create a Spotify playlist called 'Ranker Promote', link it under Settings → Elo Modifier Rules with +50 Elo, and drop songs into it whenever a Tier 3 song surprises you. Tap 'Apply' later to bump those songs up for faster Tier 2 matchups.",
                ),
            ),
            liveDefaultSummary = "Optional · Supports custom positive/negative Elo deltas and Tier 1 exclusion toggle",
            keywords = listOf("modifier", "promote", "demote", "historic", "rule", "delta", "nudge"),
        ),
        GuideTopic(
            id = GuideTopicId.SYNC_CACHE_AND_BACKUP,
            category = GuideCategory.SETTINGS_REFERENCE,
            title = "Background Sync, Cache & Bulk Staging, and Backups",
            shortSummary = "Keep play history fresh automatically, save API calls, and protect your Elo database.",
            whatItDoes = "Background Play Sync periodically checks your Spotify Recently Played feed so Listening Sessions appear automatically. The Offline Notification Logger captures plays from Spotify's media notification even when you're offline or listening beyond Spotify's 50-track recent-play limit—cross-source plays are reconciled 1-to-1 within ±10 minutes to prevent double-counting, and each song is placed into at most one session per hour (while genuine replays still count toward play totals and Effective Score). Cache Cumulative & Liked Songs reuses cached playlists during audits and syncs to cut API calls, Stage Edits for Bulk Commit queues playlist edits for batched commits, and Google Drive Backups save your full Elo database safely to the cloud.",
            whyUseIt = "Enable Background Sync (30m or 1h) plus Offline Notification Logger if you listen in long stretches or offline flights so no plays are missed. Turn on Google Drive Auto-Backup so switching phones never loses months of rankings.",
            examples = listOf(
                GuideExample(
                    title = "Fast Library Sync vs. Full Re-Seed",
                    body = "Added 5 new songs to Tier 2? Tap 'Sync Library' on the Leaderboard (checks tier snapshots fast and preserves all existing Elo). Only use 'Re-Seed Database' in Settings if you intentionally want to rebuild starting ratings from scratch.",
                ),
            ),
            liveDefaultSummary = "Background sync default: every 30m · Offline Notification Logger: On by default",
            keywords = listOf("sync", "background", "offline", "notification", "cache", "backup", "google drive", "restore", "export"),
        ),
        GuideTopic(
            id = GuideTopicId.WORKFLOW_NEW_USER_FIRST_WEEK,
            category = GuideCategory.WORKFLOWS,
            title = "Workflow: Your First Week with Spotify Ranker",
            shortSummary = "A simple Day 1 → Day 7 path from Liked Songs to a calibrated leaderboard.",
            whatItDoes = "Shows the easiest low-effort way to go from a brand-new install to meaningful Elo ratings and tier suggestions in your first week.",
            whyUseIt = "Trying to rank hundreds of songs on Day 1 causes fatigue. Letting your natural listening sessions drive early matchups produces much more accurate ratings with just a few minutes a day.",
            examples = listOf(
                GuideExample(
                    title = "Day 1 — Guided Setup (3 minutes)",
                    body = "Connect Spotify, pick 1–4 tiers, let the wizard generate playlists (or link existing ones), import Liked Songs into your starting tier, and seed your database.",
                ),
                GuideExample(
                    title = "Days 2–6 — Rank After Listening (2 min/day)",
                    body = "Open the Rank tab after a commute or workout. Tap 'Rank Burst' on your newest Listening Session (or 'Order Session' for 3–7 song runs), plus 5–10 Quick Compare cards whenever you have a spare minute.",
                ),
                GuideExample(
                    title = "Day 7 — First Suggestions & Audit Check (3 minutes)",
                    body = "Visit Suggestions → Tier Moves to promote early breakout favorites, run a quick 'Tiers Only' Audit if you added songs in Spotify, and turn on Google Drive Backup in Settings.",
                ),
            ),
            liveDefaultSummary = "Recommended pace: 1–2 Listening Sessions + 10 Quick Compares per day",
            keywords = listOf("workflow", "first week", "new user", "guide", "routine", "start", "example"),
        ),
        GuideTopic(
            id = GuideTopicId.WORKFLOW_WEEKLY_MAINTENANCE,
            category = GuideCategory.WORKFLOWS,
            title = "Workflow: 5-Minute Weekly Maintenance",
            shortSummary = "Keep your Spotify playlists, album versions, and tiers cleanly in sync.",
            whatItDoes = "A repeatable weekly routine that keeps your local Elo database and Spotify playlists aligned without unnecessary API calls.",
            whyUseIt = "Running these steps in order avoids redundant fetches and keeps your cumulative playlists, Tier 1 sort order, and album versions spotless.",
            examples = listOf(
                GuideExample(
                    title = "Step 1 — Sync New Songs (Leaderboard → Sync Library)",
                    body = "Pulls any new songs you added to your tier playlists during the week while preserving every existing Elo score.",
                ),
                GuideExample(
                    title = "Step 2 — Approve Suggestions (Suggestions Tab)",
                    body = "Apply ready Tier Moves, refresh your Effective Rotation or Listen More playlist, and optionally re-sort Tier 1 by Pure Elo.",
                ),
                GuideExample(
                    title = "Step 3 — Fast Audit & Album Upgrades (Audit Tab)",
                    body = "Run a Tiers-Only Audit to catch accidental duplicates, run Single-to-Album Upgrade for any newly released albums, and tap Auto-Populate Cumulative whenever you want your Tiers 1–2 / 1–3 playlists updated.",
                ),
            ),
            liveDefaultSummary = "Sync Library → Suggestions → Tiers-Only Audit → Auto-Populate Cumulative",
            keywords = listOf("weekly", "maintenance", "workflow", "sync", "routine", "checklist"),
        ),
    )

    private val byId: Map<GuideTopicId, GuideTopic> = allTopics.associateBy { it.id }

    fun topicById(id: GuideTopicId): GuideTopic =
        byId[id] ?: error("Missing GuideTopic entry for $id")

    fun search(query: String, category: GuideCategory? = null): List<GuideTopic> {
        val trimmed = query.trim().lowercase()
        return allTopics.filter { topic ->
            val categoryMatch = category == null || topic.category == category
            if (!categoryMatch) return@filter false
            if (trimmed.isEmpty()) return@filter true
            topic.title.lowercase().contains(trimmed) ||
                topic.shortSummary.lowercase().contains(trimmed) ||
                topic.whatItDoes.lowercase().contains(trimmed) ||
                topic.whyUseIt.lowercase().contains(trimmed) ||
                topic.keywords.any { it.lowercase().contains(trimmed) } ||
                topic.examples.any {
                    it.title.lowercase().contains(trimmed) || it.body.lowercase().contains(trimmed)
                }
        }
    }
}
