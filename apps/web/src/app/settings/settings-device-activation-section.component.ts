import { ChangeDetectionStrategy, Component } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { TranslateModule } from '@ngx-translate/core';
import { postManagedCommand } from '@iptvnator/services';

/**
 * Managed Android TV shell: opens the native Device and activation screen,
 * which always shows the MAC, the device key, the status and the days left.
 * The key stays in native code (Android Keystore), never in the page.
 */
@Component({
    selector: 'app-settings-device-activation-section',
    imports: [MatButtonModule, TranslateModule],
    templateUrl: './settings-device-activation-section.component.html',
    changeDetection: ChangeDetectionStrategy.OnPush,
    styles: [':host { display: contents; }'],
})
export class SettingsDeviceActivationSectionComponent {
    open(): void {
        postManagedCommand('openActivation');
    }
}
