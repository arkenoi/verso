package com.glanc.verso;

import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.RoundedCorner;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import android.content.SharedPreferences;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.util.List;

/**
 * Reads CodeCache (a ring buffer of the most recent codes) and lets the user
 * browse them.
 *
 * Gestures:
 *   tap         → next (older) code
 *   long-press  → dialog: remove this / remove all / cancel
 *   swipe left  → next (older)
 *   swipe right → previous (newer)
 *
 * To leave the activity, use the subscreen launcher's own gesture
 * (typically a swipe up / from the edge — owned by the launcher, not us).
 */
public class DisplayActivity extends AppCompatActivity {

    private static final String TAG = "Verso";

    private List<CodeCache.Entry> entries;
    private int index = 0;
    private ImageView imageView;
    private TextView caption;
    private GestureDetector gestures;

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * Pad the caption horizontally to the display's actual bottom corner radii
     * (API 31+). Bottom corners drive the choice because the caption sits at
     * the bottom; top corners only impact the QR's white margin which we don't
     * care about. Falls back silently if the API isn't available or the display
     * reports no rounded corners.
     */
    private void applyCornerSafePadding() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;  // API 31
        try {
            Display d = getDisplay();
            if (d == null) return;
            RoundedCorner bl = d.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT);
            RoundedCorner br = d.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT);
            int blR = bl != null ? bl.getRadius() : 0;
            int brR = br != null ? br.getRadius() : 0;
            int hPad = Math.max(blR, brR);
            if (hPad <= 0) return;  // no rounded corners on this display
            // Vertical padding gets a small lift to keep descenders off the
            // bottom edge. Half the corner radius is empirical but reasonable.
            int vBottomPad = dp(8) + hPad / 2;
            caption.setPadding(hPad, dp(6), hPad, vBottomPad);
            Log.i(TAG, "corner-aware padding: h=" + hPad + "px, bottom=" + vBottomPad + "px"
                    + " (display " + d.getDisplayId() + ")");
        } catch (Throwable t) {
            Log.w(TAG, "applyCornerSafePadding: " + t.getMessage());
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Record whether we were launched on a non-default display.
        // We can't query the subscreen launcher's allowlist proactively, but if
        // we see ourselves running there even once, we know setup is complete.
        try {
            android.view.Display d = getDisplay();
            int id = d != null ? d.getDisplayId() : android.view.Display.DEFAULT_DISPLAY;
            if (id != android.view.Display.DEFAULT_DISPLAY) {
                getSharedPreferences("verso", MODE_PRIVATE).edit()
                        .putLong("last_subscreen_ms", System.currentTimeMillis())
                        .putInt("last_subscreen_id", id)
                        .apply();
            }
        } catch (Throwable ignored) { /* not load-bearing */ }

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 1.0f;
        getWindow().setAttributes(lp);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        imageView = new ImageView(this);
        imageView.setBackgroundColor(Color.WHITE);
        imageView.setAdjustViewBounds(true);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(imageView, ivLp);

        // Caption padding is set dynamically from the display's rounded corners
        // (API 31+, Display.getRoundedCorner) once the view is attached.
        // Static dp(40) seed matches the Titan 2 subscreen exactly and serves
        // as a sensible fallback on older Android or displays that don't
        // report corners.
        caption = new TextView(this);
        caption.setTextColor(Color.BLACK);
        caption.setBackgroundColor(Color.WHITE);
        caption.setPadding(dp(40), dp(6), dp(40), dp(14));
        caption.setTextSize(13f);
        caption.setMaxLines(2);
        caption.setLineSpacing(0f, 1.15f);
        caption.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        caption.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        root.addView(caption);

        setContentView(root);
        root.post(this::hideSystemUi);
        root.post(this::applyCornerSafePadding);

        gestures = new GestureDetector(this, new TouchListener());
        root.setOnTouchListener((v, ev) -> gestures.onTouchEvent(ev));
    }

    @Override
    protected void onResume() {
        super.onResume();
        entries = CodeCache.loadAll(this);
        index = 0; // newest
        render();
        maybeShowOnboarding();
    }

    /**
     * When the user opens Verso from the FRONT screen and we have no record of
     * ever being launched on a subscreen, walk them through the one-time setup.
     * Shown at most once per install.
     */
    private void maybeShowOnboarding() {
        int dispId;
        try {
            android.view.Display d = getDisplay();
            dispId = d != null ? d.getDisplayId() : android.view.Display.DEFAULT_DISPLAY;
        } catch (Throwable t) {
            dispId = android.view.Display.DEFAULT_DISPLAY;
        }
        if (dispId != android.view.Display.DEFAULT_DISPLAY) return;

        SharedPreferences sp = getSharedPreferences("verso", MODE_PRIVATE);
        if (sp.getLong("last_subscreen_ms", 0L) > 0) return;    // already verified
        if (sp.getBoolean("onboarding_shown", false)) return;   // already explained

        sp.edit().putBoolean("onboarding_shown", true).apply();
        Onboarding.show(this, "Set up Verso", null);
    }

    private void render() {
        if (entries == null || entries.isEmpty()) {
            imageView.setImageBitmap(null);
            boolean subscreenConfirmed = getSharedPreferences("verso", MODE_PRIVATE)
                    .getLong("last_subscreen_ms", 0L) > 0;
            caption.setText(subscreenConfirmed
                    ? "Verso — no codes yet.\nShare an image, PDF, .pkpass, or link to me."
                    : "Verso — no codes yet.\n"
                            + "Setup: Settings → Subscreen Settings → add Verso to apps.\n"
                            + "Then share anything here from any app.");
            return;
        }
        if (index >= entries.size()) index = 0;
        CodeCache.Entry e = entries.get(index);
        imageView.setImageBitmap(e.bitmap);
        caption.setText(captionFor(e, index + 1, entries.size()));
    }

    private static String captionFor(CodeCache.Entry e, int oneBased, int total) {
        StringBuilder sb = new StringBuilder();
        sb.append(oneBased).append('/').append(total);
        if (!e.format.isEmpty()) sb.append("  ·  ").append(e.format);
        if (!e.payload.isEmpty()) {
            String single = e.payload.replace('\n', ' ').replace('\r', ' ');
            String trim = single.length() > 80 ? single.substring(0, 77) + "…" : single;
            sb.append("\n").append(trim);
        }
        return sb.toString();
    }

    private void showNext() {
        if (entries == null || entries.size() <= 1) return;
        index = (index + 1) % entries.size();
        render();
    }

    private void showPrev() {
        if (entries == null || entries.size() <= 1) return;
        index = (index - 1 + entries.size()) % entries.size();
        render();
    }

    private void showActionDialog() {
        if (entries == null || entries.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle("Verso")
                .setItems(new CharSequence[]{
                        "Remove this code",
                        "Remove all (" + entries.size() + ")",
                        "Cancel"
                }, (dialog, which) -> {
                    switch (which) {
                        case 0: removeCurrent(); break;
                        case 1: removeAll(); break;
                        default: /* cancel */ break;
                    }
                })
                .show();
    }

    private void removeCurrent() {
        if (entries == null || entries.isEmpty()) return;
        CodeCache.Entry e = entries.get(index);
        CodeCache.remove(e);
        entries.remove(index);
        if (entries.isEmpty()) {
            Toast.makeText(this, "All codes cleared", Toast.LENGTH_SHORT).show();
        } else if (index >= entries.size()) {
            index = 0;
        }
        render();
    }

    private void removeAll() {
        CodeCache.clear(this);
        entries = CodeCache.loadAll(this); // empty list
        index = 0;
        Toast.makeText(this, "All codes cleared", Toast.LENGTH_SHORT).show();
        render();
    }

    private class TouchListener extends GestureDetector.SimpleOnGestureListener {
        private static final int MIN_DIST = 30;
        private static final int MIN_VEL = 100;

        @Override
        public boolean onDown(MotionEvent e) { return true; }

        @Override
        public boolean onSingleTapConfirmed(MotionEvent e) {
            showNext();
            return true;
        }

        @Override
        public void onLongPress(MotionEvent e) {
            showActionDialog();
        }

        @Override
        public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
            if (e1 == null || e2 == null) return false;
            float dx = e2.getX() - e1.getX();
            float dy = e2.getY() - e1.getY();

            // Horizontal nav only — vertical gestures left to the launcher
            // (it owns "swipe up to home" / "swipe down to notification panel").
            if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > MIN_DIST && Math.abs(vx) > MIN_VEL) {
                if (dx < 0) showNext();   // left = next (older)
                else        showPrev();   // right = prev (newer)
                return true;
            }
            return false;
        }
    }

    private void hideSystemUi() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                getWindow().setDecorFitsSystemWindows(false);
                WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    c.hide(WindowInsets.Type.systemBars());
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } catch (Throwable t) {
                Log.w(TAG, "hideSystemUi: insets controller unavailable", t);
            }
        } else {
            //noinspection deprecation
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }
}
