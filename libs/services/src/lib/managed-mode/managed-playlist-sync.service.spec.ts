import { TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import type { Playlist } from '@iptvnator/shared/interfaces';
import { DataService } from '../data.service';
import { NotificationService } from '../notifications/notification.service';
import { PlaylistsService } from '../playlists.service';
import { ManagedPlaylistOutboxService } from './managed-playlist-outbox.service';
import { ManagedPlaylistSyncService } from './managed-playlist-sync.service';

/** In-memory stand-in for the IndexedDB playlist store. */
class FakePlaylists {
    rows = new Map<string, Playlist>();
    writes = 0;
    getAllPlaylists = () => of([...this.rows.values()].map((p) => ({ ...p })));
    getPlaylistById = (id: string) =>
        of(this.rows.has(id) ? structuredClone(this.rows.get(id)!) : undefined);
    restorePlaylist = (p: Playlist) => {
        this.writes++;
        this.rows.set(p._id, structuredClone(p));
        return of(p);
    };
    deletePlaylist = (id: string) => {
        this.rows.delete(id);
        return of({ success: true });
    };
}

describe('ManagedPlaylistSyncService', () => {
    let store: FakePlaylists;
    let fetches: string[];
    let service: ManagedPlaylistSyncService;
    let notifications: { error: jest.Mock; info: jest.Mock };

    const xtream = {
        id: 3,
        name: 'Sports',
        type: 'xtream',
        position: 0,
        epg_url: null,
        server: 'http://xt.example:8080',
        username: 'bob',
        password: 'pw',
    };
    const m3u = {
        id: 7,
        name: 'Main',
        type: 'm3u',
        position: 1,
        epg_url: 'http://epg.example/guide.xml',
        url: 'http://provider.example/list.m3u',
    };

    beforeEach(() => {
        store = new FakePlaylists();
        fetches = [];
        const data = {
            fetchPlaylistDefinition: jest.fn(async (url: string) => {
                fetches.push(url);
                return {
                    playlist: {
                        header: { raw: '#EXTM3U' },
                        items: [{ name: 'One', url: 'http://s/1' }],
                    },
                    count: 1,
                    epgUrls: [],
                    detectedEpgUrls: [],
                };
            }),
        };
        notifications = { error: jest.fn(), info: jest.fn() };
        TestBed.configureTestingModule({
            providers: [
                { provide: PlaylistsService, useValue: store },
                { provide: DataService, useValue: data },
                { provide: NotificationService, useValue: notifications },
            ],
        });
        service = TestBed.inject(ManagedPlaylistSyncService);
    });

    it('adds the TV list as managed rows in list order', async () => {
        const outcome = await service.apply({ playlists: [m3u, xtream] });
        expect(outcome).toEqual({
            added: 2,
            updated: 0,
            removed: 0,
            changed: true,
        });
        const sports = store.rows.get('tvpm-3')!;
        expect(sports).toMatchObject({
            managed: true,
            position: 0,
            serverUrl: 'http://xt.example:8080',
            username: 'bob',
            password: 'pw',
        });
        const main = store.rows.get('tvpm-7')!;
        expect(main).toMatchObject({ managed: true, position: 1, count: 1 });
        expect(main.manualEpgUrls).toEqual(['http://epg.example/guide.xml']);
        expect(main.epgUrls).toContain('http://epg.example/guide.xml');
        expect(fetches).toEqual(['http://provider.example/list.m3u']);
    });

    it('writes nothing when the website did not change', async () => {
        await service.apply({ playlists: [m3u, xtream] });
        const writes = store.writes;
        const outcome = await service.apply({ playlists: [m3u, xtream] });
        expect(outcome?.changed).toBe(false);
        expect(store.writes).toBe(writes);
        expect(fetches).toHaveLength(1); // channels are not downloaded again
    });

    it('keeps favourites on rename and reorder, and only reloads channels for a new URL', async () => {
        await service.apply({ playlists: [m3u, xtream] });
        store.rows.get('tvpm-7')!.favorites = ['http://s/1'];
        await service.apply({
            playlists: [
                { ...m3u, name: 'Main HD', position: 0 },
                { ...xtream, position: 1 },
            ],
        });
        const main = store.rows.get('tvpm-7')!;
        expect(main.title).toBe('Main HD');
        expect(main.position).toBe(0);
        expect(main.favorites).toEqual(['http://s/1']);
        expect(fetches).toHaveLength(1);

        await service.apply({
            playlists: [
                { ...m3u, url: 'http://provider.example/new.m3u' },
                xtream,
            ],
        });
        expect(fetches).toEqual([
            'http://provider.example/list.m3u',
            'http://provider.example/new.m3u',
        ]);
    });

    it('removes managed rows deleted on the website and never touches the user’s own rows', async () => {
        store.rows.set('mine', {
            _id: 'mine',
            title: 'Mine',
            count: 0,
            importDate: '',
            lastUsage: '',
            autoRefresh: false,
            url: 'http://mine.example/a.m3u',
        });
        await service.apply({ playlists: [m3u, xtream] });
        const outcome = await service.apply({ playlists: [xtream] });
        expect(outcome).toMatchObject({ removed: 1, changed: true });
        expect([...store.rows.keys()].sort()).toEqual(['mine', 'tvpm-3']);
        expect(store.rows.get('tvpm-3')!.position).toBe(0);
    });

    it('adopts an older row the page asked the TV to sync, keeping its favourites', async () => {
        store.rows.set('old-1', {
            _id: 'old-1',
            title: 'Old list',
            count: 1,
            importDate: '',
            lastUsage: '',
            autoRefresh: false,
            url: 'http://provider.example/old.m3u',
            favorites: ['http://s/1'],
            playlist: { header: { raw: '#EXTM3U' }, items: [] },
        });
        await service.apply({
            playlists: [
                {
                    id: 'old-1',
                    name: 'Old list renamed',
                    type: 'm3u',
                    position: 0,
                    url: 'http://provider.example/old.m3u',
                },
            ],
        });
        const row = store.rows.get('old-1')!;
        expect(row).toMatchObject({ managed: true, title: 'Old list renamed' });
        expect(row.favorites).toEqual(['http://s/1']);
        expect(fetches).toHaveLength(0); // same URL: channels are kept
    });

    it('keeps extra EPG sources added on the TV while the website EPG is unchanged', async () => {
        await service.apply({ playlists: [m3u] });
        const row = store.rows.get('tvpm-7')!;
        row.manualEpgUrls = [m3u.epg_url, 'http://epg2.example/more.xml'];
        row.epgUrls = [m3u.epg_url, 'http://epg2.example/more.xml'];
        await service.apply({
            playlists: [{ ...m3u, name: 'Main (renamed)' }],
        });
        const after = store.rows.get('tvpm-7')!;
        expect(after.title).toBe('Main (renamed)');
        expect(after.manualEpgUrls).toEqual([
            m3u.epg_url,
            'http://epg2.example/more.xml',
        ]);
        expect(after.epgUrls).toContain('http://epg2.example/more.xml');

        await service.apply({
            playlists: [{ ...m3u, epg_url: 'http://epg.example/new.xml' }],
        });
        expect(store.rows.get('tvpm-7')!.manualEpgUrls).toEqual([
            'http://epg.example/new.xml',
        ]);
    });

    it('keeps a TV playlist the shell has not confirmed yet', async () => {
        store.rows.set('new-on-tv', {
            _id: 'new-on-tv',
            title: 'Just added',
            count: 0,
            importDate: '',
            lastUsage: '',
            autoRefresh: false,
            managed: true,
            url: 'http://provider.example/new.m3u',
        });
        const outbox = TestBed.inject(ManagedPlaylistOutboxService);
        jest.spyOn(outbox, 'saving', 'get').mockReturnValue(
            new Set(['new-on-tv'])
        );
        const outcome = await service.apply({ playlists: [xtream] });
        expect(outcome?.removed).toBe(0);
        expect(store.rows.has('new-on-tv')).toBe(true);
    });

    it('reports changes the website refused', async () => {
        await service.apply({
            playlists: [xtream],
            notices: [
                { code: 'limit', name: 'Sixth' },
                { code: 'invalid', name: 'Broken' },
            ],
        });
        expect(notifications.error).toHaveBeenCalledWith('MANAGED_MODE.LIMIT', {
            name: 'Sixth',
        });
        expect(notifications.error).toHaveBeenCalledWith(
            'MANAGED_MODE.NOT_SAVED',
            { name: 'Broken' }
        );
    });

    it('queues applies so a Refresh and a periodic sync never interleave', async () => {
        const first = service.apply({ playlists: [m3u] });
        const second = service.apply({ playlists: [] });
        await Promise.all([first, second]);
        expect(store.rows.size).toBe(0);
    });

    it('ignores garbage', async () => {
        expect(await service.apply('nope')).toBeNull();
        expect(store.writes).toBe(0);
    });
});
