// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright 2026 the ScarletNX contributors
package org.scarletnx;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;
import java.util.List;

final class Exits {
    private static final String[] REASONS = {
        "unknown", "exit self", "signaled", "low memory", "crash", "crash native",
        "ANR", "initialization failure", "permission change",
        "excessive resource usage", "user requested", "user stopped",
        "dependency died", "other", "freezer", "package state change",
        "package updated"
    };

    private Exits() {}

    static String reasonName(int reason) {
        return reason >= 0 && reason < REASONS.length ? REASONS[reason] : "reason " + reason;
    }

    static String importance(int importance) {
        switch (importance) {
            case 100: return "100 foreground";
            case 125: return "125 foreground service";
            case 200: return "200 visible";
            case 230: return "230 perceptible";
            case 300: return "300 service";
            case 325: return "325 cannot save state";
            case 400: return "400 cached";
            case 1000: return "1000 gone";
            default: return String.valueOf(importance);
        }
    }

    static String of(Context context, int pid, long since) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null || Build.VERSION.SDK_INT < 30) {
            return "Android (API " + Build.VERSION.SDK_INT + ") does not report process exit reasons";
        }
        try {
            List<ApplicationExitInfo> exits = manager.getHistoricalProcessExitReasons(context.getPackageName(), pid, 0);
            ApplicationExitInfo end = null;
            for (ApplicationExitInfo exit : exits) {
                if (exit.getTimestamp() < since) continue;
                boolean pick = since > 0
                    ? (end == null || exit.getTimestamp() < end.getTimestamp())
                    : (end == null || exit.getTimestamp() > end.getTimestamp());
                if (pick) end = exit;
            }
            if (end == null) return "Android keeps no end of pid " + pid;
            String description = end.getDescription();
            return "Android says " + reasonName(end.getReason()) + " (" + end.getProcessName()
                + ", status " + end.getStatus()
                + ", importance " + importance(end.getImportance())
                + ", " + (end.getRss() >> 10) + " MiB resident)"
                + (description != null && !description.isEmpty() ? ": " + description : "");
        } catch (RuntimeException e) {
            return "Android's reason cannot be read: " + e;
        }
    }
}
