import type { NormalizedTrack } from '../types/spotify';

const SPOTIFY_API_BASE = 'https://api.spotify.com/v1';
const SPOTIFY_PROXY_BASE = '/api/spotify';

export const SPOTIFY_PAGE_LIMIT = 50;
export const PAGE_PACE_DELAY_MS = 150;
const MAX_RATE_LIMIT_RETRIES = 3;
const DEFAULT_RETRY_AFTER_SEC = 2;

interface SpotifyArtistDto {
  name?: string;
}

interface SpotifyImageDto {
  url?: string;
}

interface SpotifyAlbumDto {
  name?: string;
  images?: SpotifyImageDto[];
}

interface SpotifyTrackDto {
  id?: string | null;
  uri?: string;
  name?: string;
  type?: string;
  is_local?: boolean;
  duration_ms?: number;
  external_ids?: { isrc?: string };
  linked_from?: { id?: string };
  artists?: SpotifyArtistDto[];
  album?: SpotifyAlbumDto;
  external_urls?: { spotify?: string };
}

/**
 * Spotify 2026 Web API playlist item wrapper:
 * Uses `item` (with legacy `track` fallback for compatibility).
 */
interface SpotifyPlaylistItemEntryDto {
  item?: SpotifyTrackDto | null;
  track?: SpotifyTrackDto | null;
  is_local?: boolean;
}

/**
 * Spotify paginated container using `items` array and `next` URL cursor.
 */
interface SpotifyPaginatedResponseDto {
  items?: SpotifyPlaylistItemEntryDto[];
  next?: string | null;
  total?: number;
}

interface SpotifyErrorBodyDto {
  reason?: string;
  message?: string;
  error?: {
    status?: number;
    message?: string;
    reason?: string;
  };
}

export class SpotifyRateLimitError extends Error {
  status = 429;
  isQuotaExceeded: boolean;
  retryAfterSeconds?: number;
  partialTracks?: NormalizedTrack[];
  pagesFetched?: number;

  constructor(message: string, isQuotaExceeded: boolean, retryAfterSeconds?: number) {
    super(message);
    this.name = 'SpotifyRateLimitError';
    this.isQuotaExceeded = isQuotaExceeded;
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

export type PartialAwareError = Error & {
  status?: number;
  partialTracks?: NormalizedTrack[];
  pagesFetched?: number;
};

export function formatRetryAfterDuration(totalSeconds: number): string {
  const clamped = Math.max(1, Math.ceil(totalSeconds));
  const hours = Math.floor(clamped / 3600);
  const minutes = Math.floor((clamped % 3600) / 60);
  const seconds = clamped % 60;

  if (hours > 0) {
    const hLabel = `${hours} ${hours === 1 ? 'hour' : 'hours'}`;
    if (minutes > 0) {
      return `${hLabel} ${minutes} ${minutes === 1 ? 'minute' : 'minutes'}`;
    }
    return hLabel;
  }

  if (minutes > 0) {
    const mLabel = `${minutes} ${minutes === 1 ? 'minute' : 'minutes'}`;
    if (seconds > 0 && minutes < 10) {
      return `${mLabel} ${seconds} ${seconds === 1 ? 'second' : 'seconds'}`;
    }
    return mLabel;
  }

  return `${seconds} ${seconds === 1 ? 'second' : 'seconds'}`;
}

export function formatResetClockTime(retryAfterSeconds: number): string {
  const now = new Date();
  const resetDate = new Date(now.getTime() + Math.max(1, Math.ceil(retryAfterSeconds)) * 1000);
  const sameDay =
    resetDate.getFullYear() === now.getFullYear() &&
    resetDate.getMonth() === now.getMonth() &&
    resetDate.getDate() === now.getDate();

  return new Intl.DateTimeFormat(undefined, {
    ...(sameDay ? {} : { weekday: 'short' }),
    hour: 'numeric',
    minute: '2-digit',
  }).format(resetDate);
}

export function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => window.setTimeout(resolve, ms));
}

function toSpotifyProxyUrl(rawUrl: string): string {
  if (rawUrl.startsWith(`${SPOTIFY_PROXY_BASE}/`)) {
    return rawUrl;
  }
  const parsed = new URL(rawUrl);
  if (parsed.origin !== 'https://api.spotify.com' || !parsed.pathname.startsWith('/v1/')) {
    throw new Error('Blocked unexpected Spotify API URL.');
  }
  return `${SPOTIFY_PROXY_BASE}${parsed.pathname.slice(3)}${parsed.search}`;
}

function parseRetryAfterHeader(rawHeader: string | null): number | undefined {
  if (!rawHeader) return undefined;
  const trimmed = rawHeader.trim();
  if (!trimmed) return undefined;

  const asInt = Number.parseInt(trimmed, 10);
  if (Number.isFinite(asInt) && String(asInt) === trimmed && asInt > 0) {
    return asInt;
  }

  const parsedDate = Date.parse(trimmed);
  if (!Number.isNaN(parsedDate)) {
    const diffSec = Math.ceil((parsedDate - Date.now()) / 1000);
    if (diffSec > 0) return diffSec;
  }

  return undefined;
}

async function parse429Response(response: Response): Promise<{
  isQuotaExceeded: boolean;
  retryAfterSeconds?: number;
  apiMessage?: string;
}> {
  const rawRetryAfter =
    response.headers.get('Retry-After') ?? response.headers.get('X-Spotify-Retry-After');
  const retryAfterSeconds = parseRetryAfterHeader(rawRetryAfter);
  let isQuotaExceeded = false;
  let apiMessage: string | undefined;

  try {
    const errBody = (await response.json()) as SpotifyErrorBodyDto;
    const reason = errBody?.error?.reason ?? errBody?.reason;
    apiMessage = errBody?.error?.message ?? errBody?.message;
    if (
      reason === 'QUOTA_EXCEEDED' ||
      (typeof apiMessage === 'string' && apiMessage.toUpperCase().includes('QUOTA_EXCEEDED'))
    ) {
      isQuotaExceeded = true;
    }
  } catch {
    // Non-JSON or empty 429 body
  }

  return { isQuotaExceeded, retryAfterSeconds, apiMessage };
}

function buildRateLimitError(
  isQuotaExceeded: boolean,
  retryAfterSeconds?: number,
  apiMessage?: string,
): SpotifyRateLimitError {
  if (isQuotaExceeded) {
    const waitClause = retryAfterSeconds
      ? `Try again in ${formatRetryAfterDuration(retryAfterSeconds)} — resets around ${formatResetClockTime(retryAfterSeconds)} (Retry-After: ${retryAfterSeconds}s).`
      : `${apiMessage ? `${apiMessage}. ` : ''}Please try again later once Spotify resets your quota window.`;
    return new SpotifyRateLimitError(
      `Spotify API quota exceeded (429 QUOTA_EXCEEDED). ${waitClause}`,
      true,
      retryAfterSeconds,
    );
  }

  const waitClause = retryAfterSeconds
    ? `Wait ${formatRetryAfterDuration(retryAfterSeconds)} — resets around ${formatResetClockTime(retryAfterSeconds)}.`
    : 'Wait a moment before retrying.';
  const detail = apiMessage ? ` ${apiMessage}.` : '';
  return new SpotifyRateLimitError(
    `Spotify rate limit reached (429 Too Many Requests).${detail} ${waitClause}`,
    false,
    retryAfterSeconds,
  );
}

interface FetchOptions {
  onRateLimitWait?: (waitSeconds: number, retryAttempt: number, maxRetries: number) => void;
}

async function spotifyFetchJson<T>(
  url: string,
  accessToken: string,
  options?: FetchOptions,
  attempt = 0,
): Promise<T> {
  const response = await fetch(toSpotifyProxyUrl(url), {
    headers: {
      Authorization: `Bearer ${accessToken}`,
      Accept: 'application/json',
    },
  });

  if (response.status === 429) {
    const { isQuotaExceeded, retryAfterSeconds, apiMessage } = await parse429Response(response);

    // QUOTA_EXCEEDED: stop immediately, do NOT retry
    if (isQuotaExceeded) {
      throw buildRateLimitError(true, retryAfterSeconds, apiMessage);
    }

    // Standard rate limit: wait Retry-After (default 2s) and retry up to 3 times
    if (attempt < MAX_RATE_LIMIT_RETRIES) {
      const waitSec =
        retryAfterSeconds && retryAfterSeconds > 0 ? retryAfterSeconds : DEFAULT_RETRY_AFTER_SEC;
      options?.onRateLimitWait?.(waitSec, attempt + 1, MAX_RATE_LIMIT_RETRIES);
      await sleep(waitSec * 1000);
      return spotifyFetchJson<T>(url, accessToken, options, attempt + 1);
    }

    throw buildRateLimitError(false, retryAfterSeconds, apiMessage);
  }

  if (response.status === 401) {
    const err = new Error(
      'Spotify authorization expired (401). Please reconnect your account in Settings.',
    ) as PartialAwareError;
    err.status = 401;
    throw err;
  }

  if (response.status === 403) {
    const err = new Error(
      'Spotify denied access (403). Ensure your account is added in the Spotify Dashboard and scopes are granted.',
    ) as PartialAwareError;
    err.status = 403;
    throw err;
  }

  if (!response.ok) {
    let detail = `${response.status} ${response.statusText}`;
    try {
      const errBody = (await response.json()) as SpotifyErrorBodyDto;
      if (errBody?.error?.message) {
        detail = `${response.status}: ${errBody.error.message}`;
      }
    } catch {
      // Keep status text
    }
    const err = new Error(`Spotify API error (${detail})`) as PartialAwareError;
    err.status = response.status;
    throw err;
  }

  return (await response.json()) as T;
}

function normalizeTrackDto(
  raw: SpotifyTrackDto | null | undefined,
  entryIsLocal?: boolean,
): NormalizedTrack | null {
  if (!raw) return null;
  // Skip podcast episodes or non-track items
  if (raw.type && raw.type !== 'track') return null;

  const canonicalId = raw.id || raw.uri;
  if (!canonicalId) return null;

  const artistNames =
    raw.artists
      ?.map((artist) => artist.name?.trim())
      .filter((name): name is string => Boolean(name))
      .join(', ') || 'Unknown Artist';

  const uri = raw.uri || `spotify:track:${canonicalId}`;
  const isLocal = Boolean(entryIsLocal || raw.is_local || uri.startsWith('spotify:local:'));

  return {
    id: canonicalId,
    linkedFromId: raw.linked_from?.id,
    isrc: raw.external_ids?.isrc?.trim().toUpperCase() || undefined,
    durationMs:
      typeof raw.duration_ms === 'number' && raw.duration_ms > 0 ? raw.duration_ms : undefined,
    isLocal,
    name: raw.name?.trim() || 'Untitled Track',
    artists: artistNames,
    albumName: raw.album?.name?.trim() || '',
    albumImageUrl:
      raw.album?.images?.[raw.album.images.length - 1]?.url || raw.album?.images?.[0]?.url,
    spotifyUrl: raw.external_urls?.spotify,
    uri,
  };
}

export interface PaginatedFetchResult {
  tracks: NormalizedTrack[];
  pagesFetched: number;
}

interface SpotifyPlaylistMetaDto {
  name?: string;
}

/**
 * Fetches the display name of a Spotify playlist, returning null if unavailable.
 * Re-throws rate-limit / quota / auth errors so the audit stops cleanly without extra requests.
 */
export async function fetchPlaylistName(
  accessToken: string,
  playlistId: string,
  options?: FetchOptions,
): Promise<string | null> {
  try {
    const encodedId = encodeURIComponent(playlistId);
    const meta = await spotifyFetchJson<SpotifyPlaylistMetaDto>(
      `${SPOTIFY_API_BASE}/playlists/${encodedId}?fields=name`,
      accessToken,
      options,
    );
    const name = meta.name?.trim();
    return name || null;
  } catch (err) {
    if (err instanceof SpotifyRateLimitError) {
      throw err;
    }
    const status = (err as PartialAwareError).status;
    if (status === 401 || status === 403) {
      throw err;
    }
    return null;
  }
}

/**
 * Fetches every track in a Spotify playlist using the 2026 `/items` endpoint
 * (with `limit=50`, sequential pagination, and ~150ms pacing between pages).
 * On mid-pagination failure, attaches `partialTracks` and `pagesFetched` to the thrown error.
 */
export async function fetchAllPlaylistTracks(
  accessToken: string,
  playlistId: string,
  onPageProgress?: (page: number, loadedTracks: number) => void,
  options?: FetchOptions,
): Promise<PaginatedFetchResult> {
  const encodedId = encodeURIComponent(playlistId);
  let nextUrl: string | null =
    `${SPOTIFY_API_BASE}/playlists/${encodedId}/items?limit=${SPOTIFY_PAGE_LIMIT}`;
  const tracks: NormalizedTrack[] = [];
  let pagesFetched = 0;

  try {
    while (nextUrl) {
      if (pagesFetched > 0) {
        await sleep(PAGE_PACE_DELAY_MS);
      }

      let pageData: SpotifyPaginatedResponseDto;
      try {
        pageData = await spotifyFetchJson<SpotifyPaginatedResponseDto>(
          nextUrl,
          accessToken,
          options,
        );
      } catch (err) {
        const status = (err as PartialAwareError).status;
        // Graceful fallback if gateway requires legacy `/tracks` path on page 1
        if (pagesFetched === 0 && status === 404 && nextUrl.includes('/items?')) {
          nextUrl = `${SPOTIFY_API_BASE}/playlists/${encodedId}/tracks?limit=${SPOTIFY_PAGE_LIMIT}`;
          pageData = await spotifyFetchJson<SpotifyPaginatedResponseDto>(
            nextUrl,
            accessToken,
            options,
          );
        } else {
          throw err;
        }
      }

      pagesFetched += 1;
      for (const entry of pageData.items ?? []) {
        const normalized = normalizeTrackDto(entry.item ?? entry.track, entry.is_local);
        if (normalized) {
          tracks.push(normalized);
        }
      }

      onPageProgress?.(pagesFetched, tracks.length);
      nextUrl = pageData.next ?? null;
    }

    return { tracks, pagesFetched };
  } catch (err) {
    const enriched = (err instanceof Error ? err : new Error(String(err))) as PartialAwareError;
    enriched.partialTracks = tracks;
    enriched.pagesFetched = pagesFetched;
    throw enriched;
  }
}

/**
 * Fetches all saved tracks in the user's Liked Songs library (`/me/tracks`),
 * using `limit=50` and ~150ms pacing between paginated pages.
 */
export async function fetchAllLikedSongs(
  accessToken: string,
  onPageProgress?: (page: number, loadedTracks: number) => void,
  options?: FetchOptions,
): Promise<PaginatedFetchResult> {
  let nextUrl: string | null = `${SPOTIFY_API_BASE}/me/tracks?limit=${SPOTIFY_PAGE_LIMIT}`;
  const tracks: NormalizedTrack[] = [];
  let pagesFetched = 0;

  try {
    while (nextUrl) {
      if (pagesFetched > 0) {
        await sleep(PAGE_PACE_DELAY_MS);
      }

      const pageData: SpotifyPaginatedResponseDto =
        await spotifyFetchJson<SpotifyPaginatedResponseDto>(nextUrl, accessToken, options);
      pagesFetched += 1;

      for (const entry of pageData.items ?? []) {
        const normalized = normalizeTrackDto(entry.item ?? entry.track, entry.is_local);
        if (normalized) {
          tracks.push(normalized);
        }
      }

      onPageProgress?.(pagesFetched, tracks.length);
      nextUrl = pageData.next ?? null;
    }

    return { tracks, pagesFetched };
  } catch (err) {
    const enriched = (err instanceof Error ? err : new Error(String(err))) as PartialAwareError;
    enriched.partialTracks = tracks;
    enriched.pagesFetched = pagesFetched;
    throw enriched;
  }
}

async function spotifyWriteRequest(
  url: string,
  method: 'POST' | 'PUT' | 'DELETE',
  accessToken: string,
  body?: unknown,
  attempt = 0,
): Promise<void> {
  const response = await fetch(toSpotifyProxyUrl(url), {
    method,
    headers: {
      Authorization: `Bearer ${accessToken}`,
      Accept: 'application/json',
      ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
    },
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
  });

  if (response.status === 429) {
    const { isQuotaExceeded, retryAfterSeconds, apiMessage } = await parse429Response(response);
    if (isQuotaExceeded) {
      throw buildRateLimitError(true, retryAfterSeconds, apiMessage);
    }
    if (attempt < MAX_RATE_LIMIT_RETRIES) {
      const waitSec =
        retryAfterSeconds && retryAfterSeconds > 0 ? retryAfterSeconds : DEFAULT_RETRY_AFTER_SEC;
      await sleep(waitSec * 1000);
      return spotifyWriteRequest(url, method, accessToken, body, attempt + 1);
    }
    throw buildRateLimitError(false, retryAfterSeconds, apiMessage);
  }

  if (response.status === 401) {
    throw new Error('Spotify authorization expired (401). Reconnect your account in Settings.');
  }

  if (response.status === 403) {
    throw new Error(
      'Missing edit permission (403). Click "Reconnect Spotify" to grant playlist & library modify permissions.',
    );
  }

  if (!response.ok) {
    let detail = `${response.status} ${response.statusText}`;
    try {
      const errBody = (await response.json()) as SpotifyErrorBodyDto;
      if (errBody?.error?.message) {
        detail = `${response.status}: ${errBody.error.message}`;
      }
    } catch {
      // Keep status text
    }
    const err = new Error(`Spotify API error (${detail})`) as PartialAwareError;
    err.status = response.status;
    throw err;
  }
}

/**
 * Adds a track to a Spotify playlist using the 2026 `/items` endpoint (with `/tracks` fallback).
 */
export async function addTrackToPlaylist(
  accessToken: string,
  playlistId: string,
  track: NormalizedTrack,
): Promise<void> {
  if (track.isLocal || track.uri.startsWith('spotify:local:')) {
    throw new Error(
      'Spotify does not allow adding local files via the Web API. Add this track manually in Spotify.',
    );
  }

  const encodedId = encodeURIComponent(playlistId);
  try {
    await spotifyWriteRequest(
      `${SPOTIFY_API_BASE}/playlists/${encodedId}/items`,
      'POST',
      accessToken,
      { uris: [track.uri] },
    );
  } catch (err) {
    const status = (err as PartialAwareError).status;
    if (status === 404 || status === 405) {
      await spotifyWriteRequest(
        `${SPOTIFY_API_BASE}/playlists/${encodedId}/tracks`,
        'POST',
        accessToken,
        { uris: [track.uri] },
      );
    } else {
      throw err;
    }
  }
}

/**
 * Saves a track to the user's Liked Songs library (tries 2026 `/me/library`, falls back to `/me/tracks`).
 */
export async function addTrackToLikedSongs(
  accessToken: string,
  track: NormalizedTrack,
): Promise<void> {
  if (track.isLocal || track.uri.startsWith('spotify:local:')) {
    throw new Error('Local files cannot be saved to Liked Songs via the Spotify Web API.');
  }

  try {
    await spotifyWriteRequest(
      `${SPOTIFY_API_BASE}/me/library?uris=${encodeURIComponent(track.uri)}`,
      'PUT',
      accessToken,
    );
  } catch (err) {
    const status = (err as PartialAwareError).status;
    if (status === 400 || status === 404 || status === 405) {
      await spotifyWriteRequest(`${SPOTIFY_API_BASE}/me/tracks`, 'PUT', accessToken, {
        ids: [track.id],
      });
    } else {
      throw err;
    }
  }
}

/**
 * Removes all occurrences of a track URI from a Spotify playlist (2026 `/items` endpoint with `/tracks` fallback).
 */
export async function removeTrackFromPlaylist(
  accessToken: string,
  playlistId: string,
  track: NormalizedTrack,
): Promise<void> {
  const encodedId = encodeURIComponent(playlistId);
  try {
    await spotifyWriteRequest(
      `${SPOTIFY_API_BASE}/playlists/${encodedId}/items`,
      'DELETE',
      accessToken,
      { items: [{ uri: track.uri }] },
    );
  } catch (err) {
    const status = (err as PartialAwareError).status;
    if (status === 400 || status === 404 || status === 405) {
      await spotifyWriteRequest(
        `${SPOTIFY_API_BASE}/playlists/${encodedId}/tracks`,
        'DELETE',
        accessToken,
        { tracks: [{ uri: track.uri }] },
      );
    } else {
      throw err;
    }
  }
}
