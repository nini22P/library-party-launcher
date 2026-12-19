// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026 the ScarletNX contributors
package org.scarletnx;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Insets;
import android.media.MediaScannerConnection;
import android.os.Build;
import android.os.Bundle;
import android.system.ErrnoException;
import android.system.Os;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLSurface;

/**
 * Hosts libscarletnx.so in its own :game process.
 * Must stay in package org.scarletnx so libscarletnx.so's JNI symbols bind directly.
 */
public class GameActivity extends SDLActivity {
    public static final String EXTRA_ARGS = "args";

    private static FileOutputStream runLog;

    private final BroadcastReceiver powerReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            nativePowerChanged();
        }
    };
    private boolean powerReceiverRegistered;

    private native void nativePowerChanged();
    private native void nativeTrimMemory(int level);

    @Override
    protected void onCreate(Bundle state) {
        try {
            Os.setenv("HOME", getFilesDir().getPath(), true);
        } catch (ErrnoException ignored) {
        }
        super.onCreate(state);
        keepOutput();
        registerPowerReceiver();
    }

    private void keepOutput() {
        try {
            File base = getExternalFilesDir(null);
            if (base == null) base = getFilesDir();
            File file = new File(base, ".scarletnx/state/last-run.log");
            File folder = file.getParentFile();
            if (folder != null && !folder.isDirectory() && !folder.mkdirs()) return;
            runLog = new FileOutputStream(file, false);
            Os.dup2(runLog.getFD(), 1);
            Os.dup2(runLog.getFD(), 2);
        } catch (Exception e) {
            runLog = null;
        }
    }

    private void registerPowerReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_POWER_CONNECTED);
        filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(powerReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(powerReceiver, filter);
        }
        powerReceiverRegistered = true;
    }

    @Override
    protected String[] getLibraries() {
        return new String[] {"scarletnx"};
    }

    @Override
    protected String getMainFunction() {
        return "main";
    }

    @Override
    protected String[] getArguments() {
        String[] args = getIntent().getStringArrayExtra(EXTRA_ARGS);
        return args != null ? args : new String[0];
    }

    @Override
    protected SDLSurface createSDLSurface(Context context) {
        return new SDLSurface(context) {
            final Runnable hide = () -> hideBars(this);

            @Override
            public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                WindowInsets result = super.onApplyWindowInsets(view, insets);
                if (Build.VERSION.SDK_INT >= 30) {
                    Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    SDLActivity.onNativeInsetsChanged(safe.left, safe.right, safe.top, safe.bottom);
                    removeCallbacks(hide);
                    if (insets.isVisible(WindowInsets.Type.statusBars())
                        || insets.isVisible(WindowInsets.Type.navigationBars())) {
                        postDelayed(hide, 2000);
                    }
                } else {
                    DisplayCutout cut = Build.VERSION.SDK_INT >= 28 ? insets.getDisplayCutout() : null;
                    SDLActivity.onNativeInsetsChanged(
                        Math.max(insets.getSystemWindowInsetLeft(), cut != null ? cut.getSafeInsetLeft() : 0),
                        Math.max(insets.getSystemWindowInsetRight(), cut != null ? cut.getSafeInsetRight() : 0),
                        Math.max(insets.getSystemWindowInsetTop(), cut != null ? cut.getSafeInsetTop() : 0),
                        Math.max(insets.getSystemWindowInsetBottom(), cut != null ? cut.getSafeInsetBottom() : 0)
                    );
                }
                return result;
            }
        };
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars(mSurface);
    }

    private static void hideBars(View view) {
        WindowInsetsController bars =
            Build.VERSION.SDK_INT >= 30 && view != null ? view.getWindowInsetsController() : null;
        if (mFullscreenModeActive && bars != null) {
            bars.hide(WindowInsets.Type.systemBars());
        }
    }

    /** Called by libscarletnx.so (sdl3.c) when sharing a crash/run log. */
    public void share(String path) {
        MediaScannerConnection.scanFile(this, new String[] {path}, new String[] {"text/plain"}, (file, uri) -> {
            if (uri == null) return;
            Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "ScarletNX log"));
        });
    }

    /** Called by libscarletnx.so (sdl3.c) to query how a previous game process ended. */
    public byte[] exitReason(int pid, long since) {
        return Exits.of(this, pid, since).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void onTrimMemory(int level) {
        nativeTrimMemory(level);
        super.onTrimMemory(level);
    }

    @Override
    protected void onDestroy() {
        if (powerReceiverRegistered) {
            unregisterReceiver(powerReceiver);
            powerReceiverRegistered = false;
        }
        super.onDestroy();
        System.exit(0);
    }
}
