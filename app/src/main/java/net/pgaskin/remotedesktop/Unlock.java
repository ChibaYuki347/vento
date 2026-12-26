// SPDX-FileCopyrightText: 2026 ChibaYuki347
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop;

import android.content.Context;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;

/**
 * The phone's own fingerprint or lock screen prompt, before something that
 * whoever is holding an unlocked phone should not be able to do.
 *
 * <p>A platform class, so it adds no dependency. A phone with no screen lock
 * goes ahead, since there is nothing to ask for.
 */
final class Unlock {

    private static final int ALLOWED = BiometricManager.Authenticators.DEVICE_CREDENTIAL
            | BiometricManager.Authenticators.BIOMETRIC_WEAK;

    private Unlock() {
    }

    /**
     * @param refused run if it was cancelled or could not be shown, or null. A
     *                finger that was not recognized is neither: the prompt stays
     * @return cancels the prompt, or null if there was nothing to ask for
     */
    static CancellationSignal ask(Context ctx, String title, String message,
                                  Runnable then, Runnable refused) {
        final BiometricManager manager = ctx.getSystemService(BiometricManager.class);
        if (manager == null || manager.canAuthenticate(ALLOWED)
                != BiometricManager.BIOMETRIC_SUCCESS) {
            then.run();
            return null;
        }
        final CancellationSignal cancel = new CancellationSignal();
        new BiometricPrompt.Builder(ctx)
                .setTitle(title)
                .setDescription(message)
                // Without this a face would still need a button pressed.
                .setConfirmationRequired(false)
                // No negative button: the builder rejects one together with a
                // device credential, whose screen has its own cancel.
                .setAllowedAuthenticators(ALLOWED)
                .build()
                .authenticate(cancel, ctx.getMainExecutor(),
                        new BiometricPrompt.AuthenticationCallback() {
                            @Override
                            public void onAuthenticationSucceeded(
                                    BiometricPrompt.AuthenticationResult result) {
                                then.run();
                            }

                            @Override
                            public void onAuthenticationError(int code, CharSequence text) {
                                if (refused != null) {
                                    refused.run();
                                }
                            }
                        });
        return cancel;
    }
}
