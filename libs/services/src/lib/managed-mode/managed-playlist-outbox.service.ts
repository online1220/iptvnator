import { inject, Injectable } from '@angular/core';
import type { Playlist } from '@iptvnator/shared/interfaces';
import { NotificationService } from '../notifications/notification.service';
import {
    isManagedShell,
    managedChangeFor,
    MANAGED_RESULT_EVENT,
    postManagedCommand,
    type ManagedNotice,
} from './managed-mode';

/** `off` outside the shell; otherwise the shell's answer. */
export type ManagedOutboxResult = 'off' | 'ok' | 'invalid' | 'type' | 'id';

interface Waiting {
    resolve: (result: ManagedOutboxResult) => void;
    id: string;
    name?: string;
    timer: ReturnType<typeof setTimeout>;
}

/** The shell answers at once (it queues the website call); this only guards a lost message. */
const ANSWER_TIMEOUT_MS = 30_000;

/**
 * Sends the page's playlist adds, edits and deletes to the native shell, which
 * queues them for the website (also offline) and sends them in order. The page
 * has already written its own copy; this tracks which IDs are in flight so a
 * list that crossed a change on the way never deletes or resurrects that row.
 */
@Injectable({ providedIn: 'root' })
export class ManagedPlaylistOutboxService {
    private readonly notifications = inject(NotificationService, {
        optional: true,
    });
    private readonly waiting = new Map<string, Waiting>();
    private readonly savingIds = new Map<string, number>();
    private readonly deletingIds = new Map<string, number>();
    private listening = false;
    private counter = 0;

    /** IDs saved on the page that the shell has not confirmed yet. */
    get saving(): ReadonlySet<string> {
        return new Set(this.savingIds.keys());
    }

    /** IDs deleted on the page that the shell has not confirmed yet. */
    get deleting(): ReadonlySet<string> {
        return new Set(this.deletingIds.keys());
    }

    /** True when this playlist type may be added on the TV (M3U URL or Xtream). */
    canSync(playlist: Partial<Playlist>): boolean {
        return managedChangeFor(playlist) !== null;
    }

    /**
     * The row to store for a new playlist. In the shell it carries the managed
     * marker; any type without a web address (file, pasted text) and Stalker
     * portals are refused there, with a message.
     */
    forAdd<T extends Partial<Playlist>>(playlist: T): T {
        if (!isManagedShell()) return playlist;
        if (!this.canSync(playlist)) {
            this.notifications?.error('MANAGED_MODE.TYPE_NOT_ALLOWED');
            throw new Error('MANAGED_MODE.TYPE_NOT_ALLOWED');
        }
        return { ...playlist, managed: true };
    }

    save(playlist: Partial<Playlist>): Promise<ManagedOutboxResult> {
        if (!isManagedShell()) return Promise.resolve('off');
        const change = managedChangeFor(playlist);
        if (!change) return Promise.resolve('type');
        return this.send(change.id, this.savingIds, change.name, (requestId) =>
            postManagedCommand('managedSave', requestId, JSON.stringify(change))
        );
    }

    delete(id: string): Promise<ManagedOutboxResult> {
        if (!isManagedShell()) return Promise.resolve('off');
        return this.send(id, this.deletingIds, undefined, (requestId) =>
            postManagedCommand('managedDelete', requestId, id)
        );
    }

    /** Website refusals reported after a sync (the shell already undid them). */
    report(notices: readonly ManagedNotice[] | undefined): void {
        for (const notice of notices ?? []) {
            this.notifications?.error(
                notice.code === 'limit'
                    ? 'MANAGED_MODE.LIMIT'
                    : 'MANAGED_MODE.NOT_SAVED',
                { name: notice.name }
            );
        }
    }

    private send(
        id: string,
        inFlight: Map<string, number>,
        name: string | undefined,
        post: (requestId: string) => boolean
    ): Promise<ManagedOutboxResult> {
        this.listen();
        const requestId = `r${Date.now().toString(36)}-${++this.counter}`;
        inFlight.set(id, (inFlight.get(id) ?? 0) + 1);
        return new Promise((resolve) => {
            const done = (result: ManagedOutboxResult) => {
                clearTimeout(entry.timer);
                this.waiting.delete(requestId);
                const left = (inFlight.get(id) ?? 1) - 1;
                if (left > 0) inFlight.set(id, left);
                else inFlight.delete(id);
                if (result !== 'ok' && name) {
                    this.notifications?.error('MANAGED_MODE.NOT_SAVED', {
                        name,
                    });
                }
                resolve(result);
            };
            const entry: Waiting = {
                resolve: done,
                id,
                name,
                timer: setTimeout(() => done('invalid'), ANSWER_TIMEOUT_MS),
            };
            this.waiting.set(requestId, entry);
            if (!post(requestId)) done('off');
        });
    }

    private listen(): void {
        if (this.listening) return;
        this.listening = true;
        window.addEventListener(MANAGED_RESULT_EVENT, (event) => {
            const detail = (event as CustomEvent<unknown>).detail as {
                requestId?: unknown;
                ok?: unknown;
                error?: unknown;
            } | null;
            const waiting =
                typeof detail?.requestId === 'string'
                    ? this.waiting.get(detail.requestId)
                    : undefined;
            if (!waiting) return;
            const error = detail?.error;
            waiting.resolve(
                detail?.ok === true
                    ? 'ok'
                    : error === 'type' || error === 'id'
                      ? error
                      : 'invalid'
            );
        });
    }
}
