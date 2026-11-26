import type { Playlist } from '@iptvnator/shared/interfaces';
import {
    isManagedPlaylist,
    isManagedShell,
    managedChangeFor,
    planManagedSync,
    postManagedCommand,
    toSourceDefinition,
} from './managed-mode';

describe('managed mode: the TV playlist list', () => {
    const m3u = {
        id: 7,
        name: 'Main',
        type: 'm3u',
        position: 1,
        epg_url: null,
        url: 'http://provider.example/get.php?username=u&password=p',
    };
    const xtream = {
        id: 3,
        name: 'Sports',
        type: 'xtream',
        position: 0,
        epg_url: 'http://xt.example/xmltv.php?username=bob&password=pw',
        server: 'http://xt.example:8080',
        username: 'bob',
        password: 'pw',
    };

    it('maps M3U and Xtream rows to source definitions with stable ids', () => {
        expect(toSourceDefinition(m3u)).toEqual({
            id: 'tvpm-7',
            title: 'Main',
            kind: 'm3u-url',
            url: m3u.url,
        });
        expect(toSourceDefinition(xtream)).toEqual({
            id: 'tvpm-3',
            title: 'Sports',
            kind: 'xtream',
            serverUrl: 'http://xt.example:8080',
            username: 'bob',
            password: 'pw',
        });
    });

    it('refuses malformed rows', () => {
        for (const bad of [
            null,
            'x',
            { ...m3u, id: 0 },
            { ...m3u, id: 'has space' },
            { ...m3u, id: '<script>' },
            { ...m3u, name: ' ' },
            { ...m3u, url: 'javascript:alert(1)' },
            { ...m3u, url: 'file:///etc/passwd' },
            { ...m3u, type: 'stalker' },
            { ...xtream, password: '' },
            { ...xtream, server: 'not a url' },
        ]) {
            expect(toSourceDefinition(bad)).toBeNull();
        }
    });

    it('plans upserts in website order and removes only managed rows that are gone', () => {
        const plan = planManagedSync(
            [
                { _id: 'tvpm-3', managed: true },
                { _id: 'tvpm-99', managed: true },
                { _id: 'my-own-list' },
            ],
            { playlists: [m3u, xtream, { ...m3u, id: 8, url: 'nope' }] }
        );
        expect(
            plan?.upserts.map((u) => [u.source.id, u.position, u.epgUrl])
        ).toEqual([
            ['tvpm-3', 0, xtream.epg_url],
            ['tvpm-7', 1, null],
        ]);
        expect(plan?.deleteIds).toEqual(['tvpm-99']);
    });

    it('an empty list removes every managed row but no user row', () => {
        const plan = planManagedSync(
            [
                { _id: 'tvpm-3', managed: true },
                { _id: 'mine', managed: false },
            ],
            { playlists: [] }
        );
        expect(plan).toEqual({ upserts: [], deleteIds: ['tvpm-3'] });
    });

    it('keeps the ID the page created a TV playlist with', () => {
        expect(toSourceDefinition({ ...m3u, id: 'a1B2-c3' })?.id).toBe(
            'a1B2-c3'
        );
        expect(
            toSourceDefinition({
                ...m3u,
                id: 'tvpm-3f2c1a9e-7b4d-4c8e-9a1f-0e6d2b5c8a71',
            })?.id
        ).toBe('tvpm-3f2c1a9e-7b4d-4c8e-9a1f-0e6d2b5c8a71');
    });

    it('never deletes a row being saved, never writes back a row being deleted', () => {
        const plan = planManagedSync(
            [
                { _id: 'new-on-tv', managed: true },
                { _id: 'tvpm-3', managed: true },
            ],
            { playlists: [xtream] },
            { saving: new Set(['new-on-tv']), deleting: new Set(['tvpm-3']) }
        );
        expect(plan).toEqual({ upserts: [], deleteIds: [] });
    });

    it('ignores a payload that is not a config', () => {
        expect(planManagedSync([], undefined)).toBeNull();
        expect(planManagedSync([], { playlists: 'x' })).toBeNull();
    });

    it('flags managed playlists', () => {
        expect(isManagedPlaylist({ managed: true })).toBe(true);
        expect(isManagedPlaylist({})).toBe(false);
        expect(isManagedPlaylist(null)).toBe(false);
    });

    describe('shell detection', () => {
        const scope = window as Window & { TvShell?: unknown };
        afterEach(() => delete scope.TvShell);

        it('is off in a browser', () => {
            expect(isManagedShell()).toBe(false);
            expect(postManagedCommand('managedReady')).toBe(false);
        });

        it('posts JSON commands to the Android bridge', () => {
            const postMessage = jest.fn();
            scope.TvShell = { postMessage };
            expect(isManagedShell()).toBe(true);
            expect(postManagedCommand('syncManaged')).toBe(true);
            expect(postMessage).toHaveBeenCalledWith('["syncManaged"]');
            postManagedCommand('managedDelete', 'r1', 'tvpm-3');
            expect(postMessage).toHaveBeenLastCalledWith(
                '["managedDelete","r1","tvpm-3"]'
            );
        });
    });
});

describe('managed mode: which page playlists sync', () => {
    const base = { _id: 'p1', title: ' News ' } as Partial<Playlist>;

    it('sends an M3U URL with the plugin field names', () => {
        expect(
            managedChangeFor({
                ...base,
                url: 'https://provider.example/list.m3u',
                manualEpgUrls: ['https://epg.example/guide.xml'],
            })
        ).toEqual({
            id: 'p1',
            name: 'News',
            type: 'm3u',
            url: 'https://provider.example/list.m3u',
            epg_url: 'https://epg.example/guide.xml',
        });
    });

    it('sends an Xtream login', () => {
        expect(
            managedChangeFor({
                ...base,
                serverUrl: 'http://xt.example:8080',
                username: ' bob ',
                password: 'pw',
            })
        ).toEqual({
            id: 'p1',
            name: 'News',
            type: 'xtream',
            server: 'http://xt.example:8080',
            username: 'bob',
            password: 'pw',
            epg_url: null,
        });
    });

    it('refuses everything without a web address, and Stalker portals', () => {
        for (const bad of [
            { ...base }, // pasted text
            {
                ...base,
                filePath: '/sdcard/list.m3u',
                url: 'http://a.example/l.m3u',
            },
            { ...base, url: 'file:///sdcard/list.m3u' },
            {
                ...base,
                portalUrl: 'http://portal.example/c/',
                url: 'http://portal.example/c/',
            },
            { ...base, serverUrl: 'http://xt.example', username: 'bob' },
            { ...base, title: '  ', url: 'http://a.example/l.m3u' },
            { ...base, _id: 'bad id', url: 'http://a.example/l.m3u' },
            null,
        ] as Partial<Playlist>[]) {
            expect(managedChangeFor(bad)).toBeNull();
        }
    });
});
