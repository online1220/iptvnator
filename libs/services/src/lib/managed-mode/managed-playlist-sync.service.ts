import { inject, Injectable } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import type { Playlist } from '@iptvnator/shared/interfaces';
import {
    sameSource,
    sourceFromPlaylist,
} from '@iptvnator/shared/interfaces/source-definition';
import { DataService } from '../data.service';
import { PlaylistsService } from '../playlists.service';
import { materializeSource } from '../source-sync/source-materializer';
import {
    planManagedSync,
    type ManagedConfigPayload,
    type ManagedUpsert,
} from './managed-mode';
import { ManagedPlaylistOutboxService } from './managed-playlist-outbox.service';

export interface ManagedSyncOutcome {
    added: number;
    updated: number;
    removed: number;
    /** True when anything was written, so the playlist list must reload. */
    changed: boolean;
}

/**
 * Mirrors the TV's playlist list (kept by the shell, synced both ways with the
 * website) into the local store. Rows are matched by ID, so favourites,
 * history and hidden groups survive renames and reorders; only a changed URL
 * or login reloads channels. Applies are queued, so a periodic sync and a
 * Refresh never interleave.
 */
@Injectable({ providedIn: 'root' })
export class ManagedPlaylistSyncService {
    private readonly playlists = inject(PlaylistsService);
    private readonly data = inject(DataService);
    private readonly outbox = inject(ManagedPlaylistOutboxService);
    private tail: Promise<unknown> = Promise.resolve();

    apply(payload: unknown): Promise<ManagedSyncOutcome | null> {
        const run = this.tail.then(() => this.applyNow(payload));
        this.tail = run.catch(() => undefined);
        return run;
    }

    private async applyNow(
        payload: unknown
    ): Promise<ManagedSyncOutcome | null> {
        const existing = (await firstValueFrom(
            this.playlists.getAllPlaylists()
        )) as Playlist[];
        const plan = planManagedSync(existing ?? [], payload, {
            saving: this.outbox.saving,
            deleting: this.outbox.deleting,
        });
        if (!plan) return null;
        this.outbox.report((payload as ManagedConfigPayload).notices);
        const outcome: ManagedSyncOutcome = {
            added: 0,
            updated: 0,
            removed: 0,
            changed: false,
        };
        for (const upsert of plan.upserts) {
            const current = (await firstValueFrom(
                this.playlists.getPlaylistById(upsert.source.id)
            )) as Playlist | undefined | null;
            // A row without the marker is on the list only because the page
            // asked the shell to sync it (an edit of an older row): adopt it.
            if (current && unchanged(current, upsert)) continue;
            const next = await materializeSource(
                upsert.source,
                current ?? undefined,
                this.data
            );
            next.managed = true;
            next.position = upsert.position;
            // The website keeps one EPG URL, the TV may have more: replace
            // the TV's only when the website's first one changed.
            if (!sameFirstEpg(current, upsert.epgUrl)) {
                next.manualEpgUrls = upsert.epgUrl ? [upsert.epgUrl] : [];
                next.epgUrls = mergeEpg(next, upsert.epgUrl, current);
            }
            await firstValueFrom(this.playlists.restorePlaylist(next));
            if (current) outcome.updated++;
            else outcome.added++;
        }
        for (const id of plan.deleteIds) {
            const result = await firstValueFrom(
                this.playlists.deletePlaylist(id)
            );
            if (result?.success !== false) outcome.removed++;
        }
        outcome.changed = outcome.added + outcome.updated + outcome.removed > 0;
        return outcome;
    }
}

/** The website's EPG URL is already the TV's first manual one. */
function sameFirstEpg(
    current: Playlist | null | undefined,
    epgUrl: string | null
): boolean {
    return !!current && (current.manualEpgUrls?.[0] ?? null) === epgUrl;
}

/** Same connection, title, position and EPG: nothing to write. */
function unchanged(current: Playlist, upsert: ManagedUpsert): boolean {
    return (
        current.managed === true &&
        !current.sourceSyncPending &&
        current.position === upsert.position &&
        sameFirstEpg(current, upsert.epgUrl) &&
        current.title === upsert.source.title &&
        sameSource(sourceFromPlaylist(current, false), upsert.source)
    );
}

/** Enabled EPG sources: the playlist's own detected ones plus the website's, minus the previous website EPG. */
function mergeEpg(
    next: Playlist,
    epgUrl: string | null,
    current: Playlist | null | undefined
): string[] {
    const previous = current?.manualEpgUrls ?? [];
    const kept = (next.epgUrls ?? []).filter((url) => !previous.includes(url));
    return epgUrl && !kept.includes(epgUrl) ? [...kept, epgUrl] : kept;
}
