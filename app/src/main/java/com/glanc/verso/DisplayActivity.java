package com.glanc.verso;

import android.Manifest;
import android.content.ContentUris;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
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

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.common.InputImage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

    // Media permission flow — registered in onCreate, fires when the user
    // responds to the system permission dialog.
    private final ActivityResultLauncher<String> mediaPermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(),
                    granted -> { if (granted) scanRecentMediaAsync(); });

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
        maybeOfferMediaImport();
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

    // ---------- media import: "find QRs in recent screenshots" ----------

    /**
     * When the user opens Verso on the front screen with no codes cached and we
     * haven't asked yet, request photo access. If it gets granted we scan a
     * handful of recent images and offer to import any codes we find. Asked
     * at most once per install; user can deny without being pestered again.
     */
    private void maybeOfferMediaImport() {
        if (entries != null && !entries.isEmpty()) return;     // only on empty
        SharedPreferences sp = getSharedPreferences("verso", MODE_PRIVATE);
        if (!sp.getBoolean("onboarding_shown", false)) return; // wait for setup first
        if (sp.getBoolean("media_asked", false)) {
            // Already asked once. If we still have the perm, just rescan.
            if (hasMediaPermission()) scanRecentMediaAsync();
            return;
        }
        sp.edit().putBoolean("media_asked", true).apply();
        if (hasMediaPermission()) {
            scanRecentMediaAsync();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Look for codes in your photos?")
                .setMessage("Verso can scan your last 30 photos and screenshots for "
                        + "QR codes / barcodes, then offer to import them. "
                        + "Everything stays on the device.")
                .setPositiveButton("Allow access", (d, w) -> requestMediaPermission())
                .setNegativeButton("Not now", null)
                .show();
    }

    private boolean hasMediaPermission() {
        String perm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        return ContextCompat.checkSelfPermission(this, perm)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestMediaPermission() {
        String perm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        mediaPermLauncher.launch(perm);
    }

    private void scanRecentMediaAsync() {
        Log.i(TAG, "media: starting scan");
        new Thread(() -> {
            List<Uri> uris = recentImageUris(30);
            Log.i(TAG, "media: " + uris.size() + " URI(s) to scan");
            if (uris.isEmpty()) {
                runOnUiThread(() -> Toast.makeText(this,
                        "No recent images found to scan", Toast.LENGTH_SHORT).show());
                return;
            }
            scanUris(uris, found -> runOnUiThread(() -> {
                Log.i(TAG, "media: found " + found.size() + " code(s)");
                if (found.isEmpty()) {
                    Toast.makeText(this,
                            "Scanned " + uris.size() + " image(s), no codes found",
                            Toast.LENGTH_SHORT).show();
                } else {
                    showImportDialog(found);
                }
            }));
        }, "verso-media-scan").start();
    }

    /** MediaStore query for the N most recent images (any folder). */
    private List<Uri> recentImageUris(int limit) {
        List<Uri> out = new ArrayList<>();
        String[] proj = { MediaStore.Images.Media._ID };
        // Bare ORDER BY (no inline LIMIT) — Android 11+ rejects "ORDER BY ... LIMIT N"
        // because it parses the field as pure SQL ORDER and refuses non-column tokens.
        // We cap by iteration instead.
        String order = MediaStore.Images.Media.DATE_ADDED + " DESC";
        Uri baseUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        try (android.database.Cursor c = getContentResolver().query(
                baseUri, proj, null, null, order)) {
            if (c == null) {
                Log.w(TAG, "media: query returned null cursor");
                return out;
            }
            int idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
            while (c.moveToNext() && out.size() < limit) {
                out.add(ContentUris.withAppendedId(baseUri, c.getLong(idCol)));
            }
        } catch (Throwable t) {
            Log.w(TAG, "media query failed", t);
        }
        return out;
    }

    private interface ScanCallback { void onResult(List<Barcode> all); }

    /** Load each URI as a downsampled bitmap, run ML Kit, aggregate distinct codes. */
    private void scanUris(List<Uri> uris, ScanCallback cb) {
        BarcodeScannerOptions opts = new BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build();
        com.google.mlkit.vision.barcode.BarcodeScanner scanner = BarcodeScanning.getClient(opts);
        List<Barcode> all = Collections.synchronizedList(new ArrayList<>());
        Set<String> seen = Collections.synchronizedSet(new HashSet<>());
        java.util.concurrent.atomic.AtomicInteger remaining =
                new java.util.concurrent.atomic.AtomicInteger(uris.size());

        for (Uri u : uris) {
            Bitmap bmp = safeLoadBitmap(u);
            if (bmp == null) {
                if (remaining.decrementAndGet() == 0) cb.onResult(all);
                continue;
            }
            scanner.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener(codes -> {
                        if (codes != null) {
                            for (Barcode b : codes) {
                                String raw = b.getRawValue();
                                if (raw != null && !raw.isEmpty() && seen.add(raw)) all.add(b);
                            }
                        }
                        if (remaining.decrementAndGet() == 0) cb.onResult(all);
                    })
                    .addOnFailureListener(e -> {
                        if (remaining.decrementAndGet() == 0) cb.onResult(all);
                    });
        }
    }

    /** Bounded image load — downsample anything bigger than 2048 px longest side. */
    private Bitmap safeLoadBitmap(Uri uri) {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.Source src = ImageDecoder.createSource(getContentResolver(), uri);
                return ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                    int w = info.getSize().getWidth();
                    int h = info.getSize().getHeight();
                    int longest = Math.max(w, h);
                    if (longest > 2048) {
                        float k = 2048f / longest;
                        decoder.setTargetSize(Math.round(w * k), Math.round(h * k));
                    }
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setMutableRequired(false);
                });
            } else {
                return MediaStore.Images.Media.getBitmap(getContentResolver(), uri);
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "skip image " + uri + ": " + e.getMessage());
            return null;
        }
    }

    private void showImportDialog(List<Barcode> found) {
        StringBuilder preview = new StringBuilder();
        int show = Math.min(5, found.size());
        for (int i = 0; i < show; i++) {
            String raw = found.get(i).getRawValue();
            if (raw == null) continue;
            String single = raw.replace('\n', ' ').replace('\r', ' ');
            String trim = single.length() > 60 ? single.substring(0, 57) + "…" : single;
            preview.append("• ").append(trim).append('\n');
        }
        if (found.size() > show) {
            preview.append("…and ").append(found.size() - show).append(" more");
        }
        new AlertDialog.Builder(this)
                .setTitle("Found " + found.size() + " code(s) in recent photos")
                .setMessage(preview.toString())
                .setPositiveButton("Import all", (d, w) -> importBarcodes(found))
                .setNegativeButton("Skip", null)
                .show();
    }

    private void importBarcodes(List<Barcode> found) {
        List<Bitmap> bitmaps = new ArrayList<>();
        List<String> formats = new ArrayList<>();
        List<String> payloads = new ArrayList<>();
        for (Barcode b : found) {
            String raw = b.getRawValue();
            if (raw == null || raw.isEmpty()) continue;
            Bitmap bmp = CodeRenderer.render(raw, b.getFormat(), 1024);
            if (bmp == null) continue;
            bitmaps.add(bmp);
            formats.add(CodeRenderer.formatLabel(b.getFormat()));
            payloads.add(raw);
        }
        if (bitmaps.isEmpty()) return;
        CodeCache.addBatch(this, bitmaps, formats, payloads);
        entries = CodeCache.loadAll(this);
        index = 0;
        render();
        Toast.makeText(this, "Imported " + bitmaps.size() + " code(s)", Toast.LENGTH_SHORT).show();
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
