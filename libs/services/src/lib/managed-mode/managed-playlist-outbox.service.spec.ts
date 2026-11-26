import { TestBed } from '@angular/core/testing';
import type { Playlist } from '@iptvnator/shared/interfaces';
import { NotificationService } from '../notifications/notification.service';
import { MANAGED_RESULT_EVENT } from './managed-mode';
import { ManagedPlaylistOutboxService } from './managed-playlist-outbox.service';

describe('ManagedPlaylistOutboxService', () => {
    const scope = window as Window & { TvShell?: unknown };
    let posted: unknown[][];
    let notifications: { error: jest.Mock };
    let outbox: ManagedPlaylistOutboxService;

    const m3u: Partial<Playlist> = {
        _id: 'p1',
        title: 'News',
        url: 'http://provider.example/news.m3u',
    };

    /** The shell answers the last command it received. */
    function answer(detail: Record<string, unknown>): void {
        const requestId = posted[posted.length - 1][1];
        window.dispatchEvent(
            new CustomEvent(MANAGED_RESULT_EVENT, {
                detail: { requestId, ...detail },
            })
        );
    }

    beforeEach(() => {
        posted = [];
        scope.TvShell = {
            postMessage: (message: string) => posted.push(JSON.parse(message)),
        };
        notifications = { error: jest.fn() };
        TestBed.configureTestingModule({
            providers: [
                { provide: NotificationService, useValue: notifications },
            ],
        });
        outbox = TestBed.inject(ManagedPlaylistOutboxService);
    });

    afterEach(() => delete scope.TvShell);

    it('sends a save with the plugin fields and resolves on the answer', async () => {
        const result = outbox.save(m3u);
        expect(posted[0][0]).toBe('managedSave');
        expect(JSON.parse(posted[0][2] as string)).toEqual({
            id: 'p1',
            name: 'News',
            type: 'm3u',
            url: 'http://provider.example/news.m3u',
            epg_url: null,
        });
        expect(outbox.saving.has('p1')).toBe(true);
        answer({ ok: true });
        await expect(result).resolves.toBe('ok');
        expect(outbox.saving.has('p1')).toBe(false);
        expect(notifications.error).not.toHaveBeenCalled();
    });

    it('reports a refused save', async () => {
        const result = outbox.save(m3u);
        answer({ ok: false, error: 'invalid' });
        await expect(result).resolves.toBe('invalid');
        expect(notifications.error).toHaveBeenCalledWith(
            'MANAGED_MODE.NOT_SAVED',
            { name: 'News' }
        );
    });

    it('marks deletes in flight until the shell answers', async () => {
        const result = outbox.delete('tvpm-3');
        expect(posted[0]).toEqual(['managedDelete', posted[0][1], 'tvpm-3']);
        expect(outbox.deleting.has('tvpm-3')).toBe(true);
        answer({ ok: true });
        await expect(result).resolves.toBe('ok');
        expect(outbox.deleting.size).toBe(0);
    });

    it('adds the managed marker and refuses types without a web address', () => {
        expect(outbox.forAdd(m3u)).toEqual({ ...m3u, managed: true });
        expect(() =>
            outbox.forAdd({ _id: 'f', title: 'File', filePath: '/a.m3u' })
        ).toThrow('MANAGED_MODE.TYPE_NOT_ALLOWED');
        expect(() =>
            outbox.forAdd({
                _id: 's',
                title: 'Portal',
                portalUrl: 'http://portal.example/c/',
                macAddress: '00:1A:79:00:00:01',
            })
        ).toThrow('MANAGED_MODE.TYPE_NOT_ALLOWED');
        expect(notifications.error).toHaveBeenCalledWith(
            'MANAGED_MODE.TYPE_NOT_ALLOWED'
        );
        expect(posted).toHaveLength(0);
    });

    it('does nothing outside the shell', async () => {
        delete scope.TvShell;
        const file = { _id: 'f', title: 'File', filePath: '/a.m3u' };
        expect(outbox.forAdd(file)).toBe(file);
        await expect(outbox.save(m3u)).resolves.toBe('off');
        await expect(outbox.delete('p1')).resolves.toBe('off');
    });

    it('ignores answers for other requests', async () => {
        const result = outbox.save(m3u);
        window.dispatchEvent(
            new CustomEvent(MANAGED_RESULT_EVENT, {
                detail: { requestId: 'someone-else', ok: false },
            })
        );
        expect(outbox.saving.has('p1')).toBe(true);
        answer({ ok: true });
        await expect(result).resolves.toBe('ok');
    });
});
