// SPDX-FileCopyrightText: 2026 ChibaYuki347
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import net.pgaskin.remotedesktop.control.input.AndroidScheduler;
import net.pgaskin.remotedesktop.control.input.Config;
import net.pgaskin.remotedesktop.control.input.GestureRecognizer;
import net.pgaskin.remotedesktop.control.input.HidReports;
import net.pgaskin.remotedesktop.control.input.KeySink;
import net.pgaskin.remotedesktop.control.input.KeySurface;
import net.pgaskin.remotedesktop.control.input.Keysym;
import net.pgaskin.remotedesktop.control.input.PhysicalKeyboard;
import net.pgaskin.remotedesktop.control.input.Scheduler;
import net.pgaskin.remotedesktop.control.input.TouchRouter;
import net.pgaskin.remotedesktop.control.input.ZoomSink;

import java.util.ArrayList;
import java.util.List;

/**
 * This phone as the Bluetooth keyboard and touchpad of something with a bigger
 * screen, such as a tablet showing the desktop itself.
 *
 * <p>Android only lets the app in front be one, so it is registered while this
 * screen shows and the other device loses it when the screen goes.
 */
// Every Bluetooth call is behind start(), which checks for the permission.
@SuppressLint("MissingPermission")
public final class KeyboardActivity extends Activity {

    private static final String TAG = "BluetoothKeyboard";
    private static final int PERMISSIONS = 1, ENABLE = 2, DISCOVERABLE = 3;
    private static final int DISCOVERABLE_SECONDS = 180;

    private static final String PREFS = "keyboard";
    private static final String LAST = "last_device", WINDOWS = "windows_keys";

    private final Scheduler scheduler = new AndroidScheduler();
    private final HidReports reports = new HidReports(this::send, scheduler);

    private SharedPreferences prefs;
    private BluetoothAdapter adapter;
    private BluetoothHidDevice hid;      // while the profile is there
    private BluetoothDevice device;      // while connected
    private boolean started;
    private boolean registered;
    private boolean asked;               // for the permission, this time round

    private Pad pad;
    private TextView status;
    private Button layout;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (PhysicalKeyboard.hasCompact()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        }
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        adapter = getSystemService(BluetoothManager.class).getAdapter();

        pad = new Pad(this);
        status = new TextView(this);
        status.setTextColor(getColor(R.color.session_ink));
        status.setTextSize(18);
        status.setGravity(Gravity.CENTER);
        layout = button(v -> {
            prefs.edit().putBoolean(WINDOWS, !windowsKeys()).apply();
            applyKeys();
        });
        final Button connect = button(v -> chooseDevice());
        connect.setText(R.string.keyboard_connect);

        // The bars are hidden, and with them the way back.
        final Button back = button(v -> finish());
        back.setText(R.string.keyboard_back);

        final LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(back);
        buttons.addView(connect);
        buttons.addView(layout);
        final int margin = (int) (24 * getResources().getDisplayMetrics().density);
        final FrameLayout root = new FrameLayout(this);
        root.addView(pad);
        final FrameLayout.LayoutParams middle = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        middle.setMargins(margin, 0, margin, 0);
        root.addView(status, middle);
        final FrameLayout.LayoutParams bottom = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        bottom.bottomMargin = margin;
        root.addView(buttons, bottom);
        setContentView(root);
        applyKeys();
        pad.requestFocus();
    }

    /** One that the keys typed for the other device cannot press. */
    private Button button(View.OnClickListener onClick) {
        final Button b = new Button(this);
        b.setFocusable(false);
        b.setAllCaps(false);
        b.setOnClickListener(onClick);
        return b;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        final WindowInsetsController bars = getWindow().getInsetsController();
        if (hasFocus && bars != null) {
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsets.Type.systemBars());
        }
        if (!hasFocus) {
            pad.letGo();
        }
    }

    // ---- the keys ----------------------------------------------------------

    private boolean windowsKeys() {
        return prefs.getBoolean(WINDOWS, false);
    }

    /** What Sym and Sym+Space are, for an iPad or Mac or for a Windows desktop shown on one. */
    private void applyKeys() {
        final boolean windows = windowsKeys();
        layout.setText(windows ? R.string.keyboard_keys_windows : R.string.keyboard_keys_apple);
        pad.keys.setSymKeysym(windows ? Keysym.CONTROL_L : Keysym.SUPER_L);
        pad.surface.setWheelScale(windows ? 5 : 1);
    }

    private void switchLanguage() {
        final int id = KeySink.ID_EXTENSION_KEYBOARD;
        reports.keyDown(windowsKeys() ? Keysym.ALT_L : Keysym.CONTROL_L, id);
        reports.keyDown(windowsKeys() ? '`' : ' ', id + 1);
        reports.keyUp(id + 1);
        reports.keyUp(id);
    }

    private void send(int reportId, byte[] report) {
        if (hid != null && device != null) {
            hid.sendReport(device, reportId, report);
        }
    }

    /** All of the screen, and the keyboard with its own touch surface. */
    @SuppressLint("ViewConstructor")
    private final class Pad extends View implements ZoomSink {
        final PhysicalKeyboard keys = new PhysicalKeyboard(reports);
        final KeySurface surface;
        private final GestureRecognizer gestures;
        private final TouchRouter router;

        Pad(Context ctx) {
            super(ctx);
            final Config cfg = InputSettings.config(ctx, getResources().getDisplayMetrics().density);
            // The cursor is the other device's, so a touch is not a place.
            gestures = new GestureRecognizer(cfg, reports, this, scheduler);
            gestures.setRelative(true);
            gestures.setLongPress(KeySurface.LONG_PRESS_MS, this::mayDrag);
            router = new TouchRouter(gestures);
            surface = new KeySurface(new GestureRecognizer(cfg, reports, this, scheduler),
                    scheduler, this::mayDrag);
            surface.setRelative(true);
            keys.setSymTap(surface::click);
            keys.setLanguageKey(KeyboardActivity.this::switchLanguage);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setDefaultFocusHighlightEnabled(false);
        }

        private void mayDrag() {
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        }

        void letGo() {
            final long now = SystemClock.uptimeMillis();
            keys.releaseAll();
            surface.cancel(now);
            gestures.cancelAll(now);
            reports.releaseAll();
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            return surface.onMotionEvent(ev) || router.onTouchEvent(ev);
        }

        @Override
        public boolean onGenericMotionEvent(MotionEvent ev) {
            return surface.onMotionEvent(ev) || super.onGenericMotionEvent(ev);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent ev) {
            if (surface.onKeyEvent(ev)) {
                return true;
            }
            if (ev.getRepeatCount() == 0 && PhysicalKeyboard.isCompact(ev.getDevice())) {
                surface.keyPressed(ev.getEventTime());
            }
            return keys.onKeyEvent(ev, keysym -> { }) || super.dispatchKeyEvent(ev);
        }

        // A mouse has no pinch.
        @Override
        public void zoomBegan() {
        }

        @Override
        public void zoomChanged(float factor) {
        }

        @Override
        public void zoomPanned(float screenDx, float screenDy) {
        }

        @Override
        public void zoomEnded() {
        }

        @Override
        public void scaleCentre(float screenX, float screenY) {
        }
    }

    // ---- Bluetooth ---------------------------------------------------------

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        start();
    }

    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        asked = false;
        pad.letGo();
        if (hid != null) {
            if (registered) {
                hid.unregisterApp();
            }
            adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid);
        }
        hid = null;
        device = null;
        registered = false;
    }

    private boolean allowed() {
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED;
    }

    private void start() {
        if (!started || hid != null) {
            return;
        }
        if (adapter == null) {
            status.setText(R.string.keyboard_unsupported);
            return;
        }
        if (!allowed()) {
            status.setText(R.string.keyboard_permission);
            if (!asked) {
                asked = true;
                requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT,
                        Manifest.permission.BLUETOOTH_ADVERTISE}, PERMISSIONS);
            }
            return;
        }
        if (!adapter.isEnabled()) {
            status.setText(R.string.keyboard_off);
            return;
        }
        status.setText(R.string.keyboard_starting);
        if (!adapter.getProfileProxy(this, profile, BluetoothProfile.HID_DEVICE)) {
            status.setText(R.string.keyboard_unsupported);
        }
    }

    private final BluetoothProfile.ServiceListener profile = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int which, BluetoothProfile proxy) {
            if (!started || hid != null) {
                adapter.closeProfileProxy(which, proxy);
                return;
            }
            hid = (BluetoothHidDevice) proxy;
            final BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                    getString(R.string.app_name), "Keyboard and touchpad", "Vento",
                    BluetoothHidDevice.SUBCLASS1_COMBO, HidReports.descriptor());
            if (!hid.registerApp(sdp, null, null, getMainExecutor(), callback)) {
                Log.w(TAG, "registerApp refused");
                status.setText(R.string.keyboard_unsupported);
            }
        }

        @Override
        public void onServiceDisconnected(int which) {
            hid = null;
            device = null;
            registered = false;
            status.setText(R.string.keyboard_off);
        }
    };

    private final BluetoothHidDevice.Callback callback = new BluetoothHidDevice.Callback() {
        @Override
        public void onAppStatusChanged(BluetoothDevice plugged, boolean isRegistered) {
            Log.i(TAG, "registered " + isRegistered);
            registered = isRegistered;
            if (hid == null || !isRegistered) {
                return;
            }
            status.setText(R.string.keyboard_ready);
            final String last = prefs.getString(LAST, null);
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                if (d.getAddress().equals(last)) {
                    connect(d);
                }
            }
        }

        @Override
        public void onConnectionStateChanged(BluetoothDevice d, int state) {
            Log.i(TAG, "connection state " + state);
            if (hid == null) {
                return;
            }
            if (state == BluetoothProfile.STATE_CONNECTED) {
                device = d;
                prefs.edit().putString(LAST, d.getAddress()).apply();
                reports.releaseAll();
                status.setText(getString(R.string.keyboard_connected, name(d)));
            } else if (state == BluetoothProfile.STATE_CONNECTING) {
                status.setText(getString(R.string.keyboard_connecting, name(d)));
            } else if (state == BluetoothProfile.STATE_DISCONNECTED && (device == null || device.equals(d))) {
                device = null;
                status.setText(R.string.keyboard_ready);
            }
        }

        @Override
        public void onGetReport(BluetoothDevice d, byte type, byte id, int bufferSize) {
            if (hid != null) {
                hid.replyReport(d, type, id, new byte[id == HidReports.MOUSE ? 5 : 8]);
            }
        }

        @Override
        public void onSetReport(BluetoothDevice d, byte type, byte id, byte[] data) {
            // The lock lights, which there are none of.
            if (hid != null) {
                hid.reportError(d, BluetoothHidDevice.ERROR_RSP_SUCCESS);
            }
        }
    };

    private static String name(BluetoothDevice d) {
        final String name = d.getName();
        return name == null ? "?" : name;
    }

    private void connect(BluetoothDevice d) {
        status.setText(getString(R.string.keyboard_connecting, name(d)));
        if (!hid.connect(d)) {
            status.setText(R.string.keyboard_ready);
        }
    }

    /** One paired before, or a new one, which has to come looking for this phone. */
    private void chooseDevice() {
        if (!allowed()) {
            asked = false;
            start();
            return;
        }
        if (adapter == null) {
            return;
        }
        if (!adapter.isEnabled()) {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE);
            return;
        }
        if (hid == null || !registered) {
            start();
            return;
        }
        final List<BluetoothDevice> paired = new ArrayList<>(adapter.getBondedDevices());
        final List<String> names = new ArrayList<>();
        names.add(getString(R.string.keyboard_new));
        for (BluetoothDevice d : paired) {
            names.add(name(d));
        }
        Dialogs.builder(this)
                .setTitle(R.string.keyboard_connect)
                .setItems(names.toArray(new String[0]), (dialog, which) -> {
                    if (which == 0) {
                        startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION,
                                        DISCOVERABLE_SECONDS), DISCOVERABLE);
                    } else if (hid != null && registered) {
                        connect(paired.get(which - 1));
                    }
                })
                .show();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        start();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == ENABLE) {
            start();
        } else if (request == DISCOVERABLE && result != RESULT_CANCELED && device == null) {
            status.setText(getString(R.string.keyboard_discoverable, adapter.getName()));
        }
    }
}
