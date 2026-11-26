import type { Playlist, SourceDefinition } from '@iptvnator/shared/interfaces';

/**
 * Managed mode (Android TV shell).
 *
 * The native shell registers the TV with the TV Player Manager website, keeps
 * the app token in the Android Keystore and syncs playlists both ways. The
 * page receives the TV's playlist list as this window event and sends its own
 * adds, edits and deletes back over the bridge; the token and the device key
 * never reach JavaScript. Only M3U URL and Xtream playlists can sync.
 */
export const MANAGED_CONFIG_EVENT = 'iptvnator:managed-config';
/** Native answer to one `managedSave` / `managedDelete` command. */
export const MANAGED_RESULT_EVENT = 'iptvnator:managed-result';

/** Page IDs of playlists that came from the website. */
export const MANAGED_ID_PREFIX = 'tvpm-';

/** One playlist as the shell sends it. */
export interface ManagedPlaylistPayload {
    /** Page ID: `tvpm-<n>` from the website, or the ID the page created it with. */
    id: string | number;
    name: string;
    type: 'm3u' | 'xtream';
    position?: number;
    epg_url?: string | null;
    url?: string;
    server?: string;
    username?: string;
    password?: string;
}

/** A TV change the website refused for good. */
export interface ManagedNotice {
    code: 'limit' | 'invalid';
    name: string;
}

export interface ManagedConfigPayload {
    playlists: ManagedPlaylistPayload[];
    /** Refusals from the last sync; the shell already removed or reverted them. */
    notices?: ManagedNotice[];
}

/** A page change for the shell: the plugin's playlist fields. */
export interface ManagedChange {
    id: string;
    name: string;
    type: 'm3u' | 'xtream';
    url?: string;
    server?: string;
    username?: string;
    password?: string;
    epg_url?: string | null;
}

export interface ManagedUpsert {
    source: SourceDefinition;
    position: number;
    epgUrl: string | null;
}

export interface ManagedSyncPlan {
    upserts: ManagedUpsert[];
    /** Managed rows that are no longer on the TV's list. */
    deleteIds: string[];
}

/** Rows a sync must leave alone while the shell has not answered for them yet. */
export interface ManagedSyncGuard {
    /** Saved on the page, not yet on the shell's list: never delete. */
    saving?: ReadonlySet<string>;
    /** Deleted on the page, maybe still on an older list: never write back. */
    deleting?: ReadonlySet<string>;
}

type ShellWindow = Window & {
    TvShell?: { postMessage?: (message: string) => void };
};

type ManagedCommand =
    | ['managedReady']
    | ['syncManaged']
    | ['openActivation']
    | ['managedSave', string, string]
    | ['managedDelete', string, string];

const PAGE_ID = /^[A-Za-z0-9._:-]{1,100}$/;

/**
 * True inside the Android TV shell. This fork always runs the shell in
 * managed mode: the bridge exists only on the bundled loopback origin.
 */
export function isManagedShell(): boolean {
    const scope = globalThis.window as ShellWindow | undefined;
    return typeof scope?.TvShell?.postMessage === 'function';
}

/** Sends a managed-mode command to the shell; false outside it. */
export function postManagedCommand(...command: ManagedCommand): boolean {
    const scope = globalThis.window as ShellWindow | undefined;
    const post = scope?.TvShell?.postMessage;
    if (typeof post !== 'function') return false;
    post.call(scope!.TvShell, JSON.stringify(command));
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

function pageId(value: unknown): string | null {
    if (Number.isInteger(value) && (value as number) > 0) {
        return `${MANAGED_ID_PREFIX}${value}`;
    }
    return typeof value === 'string' && PAGE_ID.test(value) ? value : null;
}

/**
 * The plugin fields of a page playlist, or null when it cannot sync: only an
 * M3U URL (http/https) or an Xtream login. Local files, pasted text and
 * Stalker portals stay off the TV in managed mode.
 */
export function managedChangeFor(
    playlist: Partial<Playlist> | null | undefined
): ManagedChange | null {
    if (!playlist || typeof playlist._id !== 'string') return null;
    if (!PAGE_ID.test(playlist._id) || playlist.portalUrl) return null;
    const name = (playlist.title ?? '').trim().slice(0, 190);
    if (!name) return null;
    const epg = httpUrl(playlist.manualEpgUrls?.[0]) ?? null;
    if (playlist.serverUrl) {
        const server = httpUrl(playlist.serverUrl);
        const username = playlist.username?.trim();
        if (!server || !username || !playlist.password) return null;
        return {
            id: playlist._id,
            name,
            type: 'xtream',
            server,
            username,
            password: playlist.password,
            epg_url: epg,
        };
    }
    const url = httpUrl(playlist.url);
    if (!url || playlist.filePath) return null;
    return { id: playlist._id, name, type: 'm3u', url, epg_url: epg };
}

/** A shell playlist as a source definition, or null when it is malformed. */
export function toSourceDefinition(item: unknown): SourceDefinition | null {
    if (!item || typeof item !== 'object') return null;
    const p = item as Partial<ManagedPlaylistPayload>;
    const id = pageId(p.id);
    if (!id) return null;
    const title =
        typeof p.name === 'string' && p.name.trim()
            ? p.name.trim().slice(0, 190)
            : '';
    if (!title) return null;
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
 * What to write: every valid playlist on the TV's list (in list order), and
 * which managed rows to remove. Rows the user added before managed mode are
 * never removed; `guard` protects rows the shell has not answered for yet.
 */
export function planManagedSync(
    existing: ReadonlyArray<Pick<Playlist, '_id' | 'managed'>>,
    payload: unknown,
    guard: ManagedSyncGuard = {}
): ManagedSyncPlan | null {
    if (
        !payload ||
        typeof payload !== 'object' ||
        !Array.isArray((payload as ManagedConfigPayload).playlists)
    ) {
        return null;
    }
    const items = [...(payload as ManagedConfigPayload).playlists].sort(
        (a, b) => (Number(a?.position) || 0) - (Number(b?.position) || 0)
    );
    const upserts: ManagedUpsert[] = [];
    const seen = new Set<string>();
    for (const item of items) {
        const source = toSourceDefinition(item);
        if (!source || seen.has(source.id)) continue;
        seen.add(source.id);
        if (guard.deleting?.has(source.id)) continue;
        upserts.push({
            source,
            position: upserts.length,
            epgUrl: httpUrl(item?.epg_url) ?? null,
        });
    }
    const deleteIds = existing
        .filter(
            (row) =>
                row.managed === true &&
                !seen.has(row._id) &&
                !guard.saving?.has(row._id)
        )
        .map((row) => row._id);
    return { upserts, deleteIds };
}
