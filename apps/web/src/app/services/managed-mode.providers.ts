import { inject, provideAppInitializer } from '@angular/core';
import { Store } from '@ngrx/store';
import { PlaylistActions } from '@iptvnator/m3u-state';
import {
    isManagedShell,
    MANAGED_CONFIG_EVENT,
    ManagedPlaylistSyncService,
    postManagedCommand,
} from '@iptvnator/services';

/**
 * Managed mode (Android TV shell): the native side syncs with the TV Player
 * Manager website at launch, every few hours and on Refresh, and dispatches
 * the playlists as a window event. This writes them to the local store and
 * reloads the playlist list when something changed. Outside the shell this
 * does nothing.
 */
export function provideManagedMode() {
    return [
        provideAppInitializer(() => {
            if (!isManagedShell()) return;
            const sync = inject(ManagedPlaylistSyncService);
            const store = inject(Store);
            window.addEventListener(MANAGED_CONFIG_EVENT, (event) => {
                void sync
                    .apply((event as CustomEvent<unknown>).detail)
                    .then((outcome) => {
                        if (outcome?.changed)
                            store.dispatch(PlaylistActions.loadPlaylists());
                    })
                    .catch(() => {
                        // The next sync retries; never log playlist contents.
                    });
            });
            // The shell answers once the page reported itself ready.
            postManagedCommand('managedReady');
        }),
    ];
}
