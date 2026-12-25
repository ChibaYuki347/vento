// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop;

import android.content.ClipboardManager;
import android.content.Context;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.textfield.TextInputEditText;

/**
 * A text field that autofill leaves alone, and that Sym+V pastes into.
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

    /**
     * Sym+V or Ctrl+V. Sym is the Titan 2 Elite's Ctrl in a session, so it is
     * here too. Before the input method, which types a letter for Sym+V.
     */
    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_V && (event.isSymPressed() || event.isCtrlPressed())) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                paste();
            }
            return true;
        }
        return super.onKeyPreIme(keyCode, event);
    }

    /** Pastes, or says why nothing was: password managers clear their copies. */
    void paste() {
        final ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
        if (cm == null || !cm.hasPrimaryClip()) {
            Toast.makeText(getContext(), R.string.paste_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        requestFocus();
        onTextContextMenuItem(android.R.id.paste);
    }
}
