// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop;

import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.text.Editable;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.textfield.TextInputEditText;

import net.pgaskin.remotedesktop.control.input.PhysicalKeyboard;

/**
 * A text field that autofill leaves alone, that Sym+V pastes into, and that
 * takes the symbols a session has on fn ({@link PhysicalKeyboard#fnSymbol}).
 *
 * <p>Autofill's popup takes the window focus, and on a phone with a physical
 * keyboard the keys then go to the popup, so nothing can be typed.
 * {@code importantForAutofill} does not prevent it: the system can be set to
 * ask for fields marked as unimportant as well, and the Titan 2 Elite's is. A
 * view of no autofill type is not asked for.
 */
public final class PlainEditText extends TextInputEditText {

    private boolean symHeld;
    private boolean fnHeld;
    private boolean fnUsed;
    private boolean fnNext;     // tapped: the next key gets the symbol

    public PlainEditText(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    public int getAutofillType() {
        return View.AUTOFILL_TYPE_NONE;
    }

    /**
     * Sym+V or Ctrl+V. Sym is the Titan 2 Elite's Ctrl in a session, so it is
     * here too. Before the input method, and Sym itself is kept from it as
     * well: the phone's own opens the keyboard picker for it, over the field.
     */
    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_SYM) {
            symHeld = event.getAction() == KeyEvent.ACTION_DOWN;
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_V
                && (symHeld || event.isSymPressed() || event.isCtrlPressed())) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                paste();
            }
            return true;
        }
        final boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (PhysicalKeyboard.isFn(event)) {
            if (!down) {
                fnNext = fnHeld && !fnUsed && !fnNext;
                fnHeld = false;
            } else if (event.getRepeatCount() == 0) {
                fnHeld = true;
                fnUsed = false;
            }
            return true;
        }
        if (down && (fnHeld || fnNext) && !KeyEvent.isModifierKey(keyCode)) {
            final char symbol = PhysicalKeyboard.fnSymbol(keyCode);
            fnUsed = fnHeld;
            fnNext = false;
            final Editable text = getText();
            if (symbol != 0 && text != null) {
                final int a = Math.max(0, getSelectionStart());
                final int b = Math.max(0, getSelectionEnd());
                text.replace(Math.min(a, b), Math.max(a, b), String.valueOf(symbol));
                return true;
            }
        }
        return super.onKeyPreIme(keyCode, event);
    }

    @Override
    protected void onFocusChanged(boolean focused, int direction, @Nullable Rect from) {
        super.onFocusChanged(focused, direction, from);
        symHeld = fnHeld = fnUsed = fnNext = false;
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
