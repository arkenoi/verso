package com.glanc.verso;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.util.Log;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

/** Shared first-run setup dialog, used by both share-receive and direct-open paths. */
final class Onboarding {

    private static final String TAG = "Verso";

    // The Titan 2 / AGUI subscreen launcher exposes this activity for managing
    // the preferred-apps list. Hard-coded by component because the device
    // doesn't advertise a public action for it.
    private static final String SUBSCREEN_LAUNCHER_PKG = "com.agui.subdisplay.launcher";
    private static final String SUBSCREEN_SETTINGS_CLS =
            "com.agui.subdisplay.launcher.settings.SettingsActivity";

    private Onboarding() {}

    /**
     * Show the setup dialog. Caller passes the dialog title (e.g. "Welcome" or
     * "1 code ready") and an onDismiss runnable that runs when the dialog
     * closes by any path (button, back, outside-tap).
     */
    static void show(Activity activity, String title, Runnable onDismiss) {
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(
                        "Verso shows codes on the Titan 2's back display.\n\n"
                                + "One-time setup:\n"
                                + "  1.  Open Settings → Subscreen Settings on the main screen\n"
                                + "  2.  Manage the preferred apps list\n"
                                + "  3.  Add Verso\n"
                                + "  4.  Open the back screen → swipe to MORE APPS → tap Verso once\n\n"
                                + "After that, future shares appear automatically.")
                .setPositiveButton("Open Subscreen Settings", (d, w) -> openSubscreenSettings(activity))
                .setNegativeButton("Got it", null)
                .setCancelable(true)
                .create();
        if (onDismiss != null) dialog.setOnDismissListener(d -> onDismiss.run());
        dialog.show();
    }

    /** Best-effort deep-link to Subscreen Settings. Falls back to general Settings on failure. */
    private static void openSubscreenSettings(Activity activity) {
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName(SUBSCREEN_LAUNCHER_PKG, SUBSCREEN_SETTINGS_CLS));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "subscreen settings activity unavailable", t);
            Toast.makeText(activity,
                    "Open Settings → Subscreen Settings manually",
                    Toast.LENGTH_LONG).show();
            try {
                activity.startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable ignored) { /* nothing more we can do */ }
        }
    }
}
