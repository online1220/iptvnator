import {
    isManagedPlaylist,
    isManagedShell,
    planManagedSync,
    postManagedCommand,
    toSourceDefinition,
} from './managed-mode';

describe('managed mode: website playlists', () => {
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
            { ...m3u, id: '7' },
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
        expect(plan?.upserts.map((u) => [u.source.id, u.position, u.epgUrl])).toEqual([
            ['tvpm-3', 0, xtream.epg_url],
            ['tvpm-7', 1, null],
        ]);
        expect(plan?.deleteIds).toEqual(['tvpm-99']);
    });

    it('an empty list removes every managed row but no user row', () => {
        const plan = planManagedSync(
            [{ _id: 'tvpm-3', managed: true }, { _id: 'mine', managed: false }],
            { playlists: [] }
        );
        expect(plan).toEqual({ upserts: [], deleteIds: ['tvpm-3'] });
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
        });
    });
});
