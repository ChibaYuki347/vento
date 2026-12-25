// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.textfield.TextInputEditText;

/**
 * A text field that autofill leaves alone.
 *
 * <p>Autofill's popup takes the window focus, and on a phone with a physical
 * keyboard the keys then go to the popup, so nothing can be typed.
 * {@code importantForAutofill} does not prevent it: the system can be set to
 * ask for fields marked as unimportant as well, and the Titan 2 Elite's is. A
 * view of no autofill type is not asked for.
 */
public final class PlainEditText extends TextInputEditText {

    public PlainEditText(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    public int getAutofillType() {
        return View.AUTOFILL_TYPE_NONE;
    }
}
