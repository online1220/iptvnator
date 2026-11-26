import type { Playlist, SourceDefinition } from '@iptvnator/shared/interfaces';

/**
 * Managed mode (Android TV shell, Phase 3).
 *
 * The native shell registers the TV with the TV Player Manager website, keeps
 * the app token in the Android Keystore and calls `/config`. The page only
 * receives the playlists, as this window event; the token and the device key
 * never reach JavaScript. Every add, edit or delete of a source happens on the
 * website; the TV mirrors it.
 */
export const MANAGED_CONFIG_EVENT = 'iptvnator:managed-config';

/** Stable local IDs: the plugin's playlist ID with a prefix. */
export const MANAGED_ID_PREFIX = 'tvpm-';

/** One playlist as `/config` sends it. */
export interface ManagedPlaylistPayload {
    id: number;
    name: string;
    type: 'm3u' | 'xtream';
    position?: number;
    epg_url?: string | null;
    url?: string;
    server?: string;
    username?: string;
    password?: string;
}

export interface ManagedConfigPayload {
    playlists: ManagedPlaylistPayload[];
}

export interface ManagedUpsert {
    source: SourceDefinition;
    position: number;
    epgUrl: string | null;
}

export interface ManagedSyncPlan {
    upserts: ManagedUpsert[];
    /** Managed rows that are no longer on the website. */
    deleteIds: string[];
}

type ShellWindow = Window & {
    TvShell?: { postMessage?: (message: string) => void };
};

/**
 * True inside the Android TV shell. This fork always runs the shell in
 * managed mode: the bridge exists only on the bundled loopback origin.
 */
export function isManagedShell(): boolean {
    const scope = globalThis.window as ShellWindow | undefined;
    return typeof scope?.TvShell?.postMessage === 'function';
}

/** Sends a managed-mode command to the shell; false outside it. */
export function postManagedCommand(
    command: 'managedReady' | 'syncManaged' | 'openActivation'
): boolean {
    const scope = globalThis.window as ShellWindow | undefined;
    const post = scope?.TvShell?.postMessage;
    if (typeof post !== 'function') return false;
    post.call(scope!.TvShell, JSON.stringify([command]));
    return true;
}

export function isManagedPlaylist(
    playlist: Pick<Playlist, 'managed'> | null | undefined
): boolean {
    return playlist?.managed === true;
}

function httpUrl(value: unknown): string | undefined {
    if (typeof value !== 'string') return undefined;
    const text = value.trim();
    if (!text || text.length > 2048) return undefined;
    try {
        const url = new URL(text);
        return url.protocol === 'http:' || url.protocol === 'https:'
            ? text
            : undefined;
    } catch {
        return undefined;
    }
}

/** A website playlist as a source definition, or null when it is malformed. */
export function toSourceDefinition(
    item: unknown
): SourceDefinition | null {
    if (!item || typeof item !== 'object') return null;
    const p = item as Partial<ManagedPlaylistPayload>;
    if (!Number.isInteger(p.id) || (p.id as number) <= 0) return null;
    const title =
        typeof p.name === 'string' && p.name.trim()
            ? p.name.trim().slice(0, 190)
            : '';
    if (!title) return null;
    const id = `${MANAGED_ID_PREFIX}${p.id}`;
    if (p.type === 'm3u') {
        const url = httpUrl(p.url);
        return url ? { id, title, kind: 'm3u-url', url } : null;
    }
    if (p.type === 'xtream') {
        const serverUrl = httpUrl(p.server);
        const username = typeof p.username === 'string' ? p.username : '';
        const password = typeof p.password === 'string' ? p.password : '';
        if (!serverUrl || !username || !password) return null;
        return { id, title, kind: 'xtream', serverUrl, username, password };
    }
    return null;
}

/**
 * What to write: every valid website playlist (in website order), and which
 * managed rows to remove. Rows the user added before managed mode are never
 * touched.
 */
export function planManagedSync(
    existing: ReadonlyArray<Pick<Playlist, '_id' | 'managed'>>,
    payload: unknown
): ManagedSyncPlan | null {
    if (
        !payload ||
        typeof payload !== 'object' ||
        !Array.isArray((payload as ManagedConfigPayload).playlists)
    ) {
        return null;
    }
    const items = [...(payload as ManagedConfigPayload).playlists].sort(
        (a, b) =>
            (Number(a?.position) || 0) - (Number(b?.position) || 0) ||
            (Number(a?.id) || 0) - (Number(b?.id) || 0)
    );
    const upserts: ManagedUpsert[] = [];
    const seen = new Set<string>();
    for (const item of items) {
        const source = toSourceDefinition(item);
        if (!source || seen.has(source.id)) continue;
        seen.add(source.id);
        upserts.push({
            source,
            position: upserts.length,
            epgUrl: httpUrl(item?.epg_url) ?? null,
        });
    }
    const deleteIds = existing
        .filter((row) => row.managed === true && !seen.has(row._id))
        .map((row) => row._id);
    return { upserts, deleteIds };
}
