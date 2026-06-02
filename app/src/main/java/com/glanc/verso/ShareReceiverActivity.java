package com.glanc.verso;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.mlkit.vision.barcode.BarcodeScanner;
import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.common.InputImage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Accepts ACTION_SEND with image/*, text/plain, application/pdf, or
 * application/vnd.apple.pkpass (and the .pkpass-by-extension fallback).
 *
 *   image/*   → ML Kit barcode scan on the bitmap
 *   pdf       → render each page, ML Kit scan each
 *   pkpass    → unzip in memory, read pass.json's barcodes[] field
 *   text/*    → check for Google Wallet URL JWT; else encode the text itself as QR
 *
 * Detected codes are re-rendered cleanly and appended to CodeCache (ring buffer).
 */
public class ShareReceiverActivity extends AppCompatActivity {

    private static final String TAG = "Verso";

    // Bounds against malicious/malformed inputs
    private static final int MAX_IMAGE_DIM = 4096;     // px, downsample anything larger
    private static final int MAX_PDF_PAGES = 20;
    private static final int MAX_PDF_PAGE_DIM = 1800;  // px longest side

    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        status = new TextView(this);
        status.setText("Scanning…");
        status.setPadding(64, 128, 64, 64);
        status.setTextSize(18f);
        setContentView(status);

        Intent intent = getIntent();
        Uri uri = extractUri(intent);
        String mime = resolveMime(intent, uri);
        String text = extractText(intent);

        try {
            if (uri != null) {
                if (mime != null && mime.startsWith("image/")) {
                    scanImage(uri);
                    return;
                }
                if ("application/pdf".equals(mime)) {
                    scanPdf(uri);
                    return;
                }
                if (isPkPass(mime, uri)) {
                    scanPkPass(uri);
                    return;
                }
                // Unknown stream — try image as last-resort guess
                scanImage(uri);
                return;
            }

            if (text != null && !text.isEmpty()) {
                handleText(text);
                return;
            }
        } catch (OutOfMemoryError oom) {
            Log.e(TAG, "OOM during share processing", oom);
            status.setText("That file was too large to process safely.");
            return;
        } catch (Throwable t) {
            Log.e(TAG, "unexpected error during share processing", t);
            status.setText("Couldn't process that share: " + t.getClass().getSimpleName());
            return;
        }

        status.setText("Verso\n\nShare to me:\n"
                + "  • an image  → I'll scan it for QR/barcodes\n"
                + "  • a PDF     → I'll scan every page\n"
                + "  • a .pkpass → I'll pull the barcode out\n"
                + "  • a link/text → I'll encode it as QR\n\n"
                + "Then tap the Verso icon on the back screen to view.");
    }

    // ---------- intent unpacking ----------

    private Uri extractUri(Intent intent) {
        if (intent == null) return null;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            if (Build.VERSION.SDK_INT >= 33) {
                return intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            } else {
                return intent.getParcelableExtra(Intent.EXTRA_STREAM);
            }
        }
        return intent.getData();
    }

    private String extractText(Intent intent) {
        if (intent == null) return null;
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return null;
        CharSequence cs = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (cs == null) return null;
        String s = cs.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private String resolveMime(Intent intent, Uri uri) {
        String m = intent != null ? intent.getType() : null;
        if (m != null && !m.isEmpty()) return m;
        if (uri != null) {
            return getContentResolver().getType(uri);
        }
        return null;
    }

    private boolean isPkPass(String mime, Uri uri) {
        if ("application/vnd.apple.pkpass".equals(mime)) return true;
        if (uri != null) {
            String s = uri.toString().toLowerCase();
            if (s.endsWith(".pkpass")) return true;
        }
        return false;
    }

    // ---------- image path ----------

    private void scanImage(Uri uri) {
        Bitmap bitmap;
        try {
            bitmap = loadBitmap(uri);
        } catch (IOException e) {
            Log.e(TAG, "image load failed", e);
            status.setText("Could not read image: " + e.getMessage());
            return;
        }
        scanBitmaps(Collections.singletonList(bitmap), this::cacheScannedBarcodes);
    }

    private Bitmap loadBitmap(Uri uri) throws IOException {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.Source src = ImageDecoder.createSource(getContentResolver(), uri);
            return ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                int w = info.getSize().getWidth();
                int h = info.getSize().getHeight();
                int longest = Math.max(w, h);
                if (longest > MAX_IMAGE_DIM) {
                    float scale = (float) MAX_IMAGE_DIM / longest;
                    decoder.setTargetSize(Math.round(w * scale), Math.round(h * scale));
                    Log.i(TAG, "image: " + w + "x" + h + " downsampled to fit "
                            + MAX_IMAGE_DIM + "px");
                }
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setMutableRequired(false);
            });
        } else {
            return MediaStore.Images.Media.getBitmap(getContentResolver(), uri);
        }
    }

    // ---------- PDF path ----------

    private void scanPdf(Uri uri) {
        List<Bitmap> pages;
        try {
            pages = renderPdfPages(uri);
        } catch (Exception e) {
            Log.e(TAG, "pdf render failed", e);
            status.setText("Could not read PDF: " + e.getMessage());
            return;
        }
        if (pages.isEmpty()) {
            status.setText("PDF has no pages");
            return;
        }
        Log.i(TAG, "pdf: rendered " + pages.size() + " page(s)");
        scanBitmaps(pages, this::cacheScannedBarcodes);
    }

    /** Render every PDF page at ~200dpi-ish, capped so we don't blow up memory. */
    private List<Bitmap> renderPdfPages(Uri uri) throws IOException {
        List<Bitmap> out = new ArrayList<>();
        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd == null) throw new IOException("could not open file descriptor");
            try (PdfRenderer renderer = new PdfRenderer(pfd)) {
                int reported = renderer.getPageCount();
                int n = Math.min(reported, MAX_PDF_PAGES);
                if (reported > MAX_PDF_PAGES) {
                    Log.w(TAG, "pdf: " + reported + " pages reported; only first "
                            + MAX_PDF_PAGES + " will be scanned");
                }
                for (int i = 0; i < n; i++) {
                    try (PdfRenderer.Page page = renderer.openPage(i)) {
                        // PDF page sizes are in points (72 dpi). Aim ~2.5× → ~180 dpi,
                        // cap longest side to MAX_PDF_PAGE_DIM.
                        float scale = 2.5f;
                        int w = Math.round(page.getWidth() * scale);
                        int h = Math.round(page.getHeight() * scale);
                        int longest = Math.max(w, h);
                        if (longest > MAX_PDF_PAGE_DIM) {
                            float k = (float) MAX_PDF_PAGE_DIM / longest;
                            w = Math.round(w * k);
                            h = Math.round(h * k);
                        }
                        if (w <= 0 || h <= 0) continue;  // defensive
                        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                        // Render onto white so transparent PDF backgrounds don't break ML Kit
                        new Canvas(bmp).drawColor(Color.WHITE);
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        out.add(bmp);
                    }
                }
            }
        }
        return out;
    }

    // ---------- pkpass path ----------

    private void scanPkPass(Uri uri) {
        List<WalletExtractor.Code> codes = PkPassExtractor.extract(this, uri);
        if (codes.isEmpty()) {
            status.setText("Couldn't find a barcode in that .pkpass");
            return;
        }
        Log.i(TAG, "pkpass: extracted " + codes.size() + " barcode(s)");
        cacheExtractedCodes(codes);
    }

    // ---------- text path ----------

    private void handleText(String text) {
        Log.i(TAG, "text-share: " + text.length() + " chars, head="
                + text.substring(0, Math.min(200, text.length())).replace('\n', ' '));

        List<WalletExtractor.Code> walletCodes = WalletExtractor.tryExtract(text);
        if (!walletCodes.isEmpty()) {
            Log.i(TAG, "wallet: extracted " + walletCodes.size() + " barcode(s) from JWT");
            cacheExtractedCodes(walletCodes);
            return;
        }

        // Fallback: encode raw text as QR. Will catch arbitrary URLs, plain text, etc.
        // Also handles Wallet save URLs where the JWT is reference-only (no inline data).
        Bitmap qr = CodeRenderer.render(text, Barcode.FORMAT_QR_CODE, 1024);
        if (qr == null) {
            status.setText("Couldn't encode that text as a QR code");
            return;
        }
        ArrayList<Bitmap> bitmaps = new ArrayList<>(1);
        ArrayList<String> formats = new ArrayList<>(1);
        ArrayList<String> payloads = new ArrayList<>(1);
        bitmaps.add(qr); formats.add("QR"); payloads.add(text);
        finishWithCache(bitmaps, formats, payloads);
    }

    // ---------- ML Kit scan over N bitmaps, async aggregation ----------

    interface BarcodesCallback {
        void onAll(List<Barcode> barcodes);
    }

    private void scanBitmaps(List<Bitmap> bitmaps, BarcodesCallback cb) {
        if (bitmaps.isEmpty()) {
            cb.onAll(Collections.emptyList());
            return;
        }
        BarcodeScannerOptions opts = new BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS)
                .build();
        BarcodeScanner scanner = BarcodeScanning.getClient(opts);
        AtomicInteger remaining = new AtomicInteger(bitmaps.size());
        List<Barcode> all = Collections.synchronizedList(new ArrayList<>());
        for (Bitmap b : bitmaps) {
            scanner.process(InputImage.fromBitmap(b, 0))
                    .addOnSuccessListener(codes -> {
                        if (codes != null) all.addAll(codes);
                        if (remaining.decrementAndGet() == 0) cb.onAll(all);
                    })
                    .addOnFailureListener(e -> {
                        Log.w(TAG, "ML Kit scan failure", e);
                        if (remaining.decrementAndGet() == 0) cb.onAll(all);
                    });
        }
    }

    // ---------- cache assembly ----------

    private void cacheScannedBarcodes(List<Barcode> barcodes) {
        if (barcodes == null || barcodes.isEmpty()) {
            Toast.makeText(this, "No barcode detected", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        ArrayList<Bitmap> bitmaps = new ArrayList<>(barcodes.size());
        ArrayList<String> formats = new ArrayList<>(barcodes.size());
        ArrayList<String> payloads = new ArrayList<>(barcodes.size());
        for (Barcode b : barcodes) {
            String raw = b.getRawValue();
            if (raw == null || raw.isEmpty()) continue;
            Bitmap qr = CodeRenderer.render(raw, b.getFormat(), 1024);
            if (qr == null) continue;
            bitmaps.add(qr);
            formats.add(formatLabel(b.getFormat()));
            payloads.add(raw);
        }
        if (bitmaps.isEmpty()) {
            Toast.makeText(this, "Detected codes had no readable value", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        finishWithCache(bitmaps, formats, payloads);
    }

    private void cacheExtractedCodes(List<WalletExtractor.Code> codes) {
        ArrayList<Bitmap> bitmaps = new ArrayList<>(codes.size());
        ArrayList<String> formats = new ArrayList<>(codes.size());
        ArrayList<String> payloads = new ArrayList<>(codes.size());
        for (WalletExtractor.Code c : codes) {
            Bitmap qr = CodeRenderer.render(c.value, c.mlkitFormat, 1024);
            if (qr == null) continue;
            bitmaps.add(qr);
            formats.add(formatLabel(c.mlkitFormat));
            payloads.add(c.value);
        }
        if (bitmaps.isEmpty()) {
            Toast.makeText(this, "Couldn't render any extracted code", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        finishWithCache(bitmaps, formats, payloads);
    }

    private void finishWithCache(List<Bitmap> bitmaps, List<String> formats, List<String> payloads) {
        int saved = CodeCache.addBatch(this, bitmaps, formats, payloads);
        Log.i(TAG, "cached " + saved + " code(s) to " + CodeCache.dir(this));

        SharedPreferences sp = getSharedPreferences("verso", MODE_PRIVATE);
        boolean subscreenConfirmed = sp.getLong("last_subscreen_ms", 0L) > 0;
        boolean onboardingShown = sp.getBoolean("onboarding_shown", false);
        String head = saved == 1 ? "1 code ready" : saved + " codes ready";

        // First-share onboarding: user shared something to Verso without ever
        // opening it from the app drawer, and we have no record of subscreen
        // setup. Show the setup dialog because the toast alone is easy to miss.
        if (!subscreenConfirmed && !onboardingShown) {
            sp.edit().putBoolean("onboarding_shown", true).apply();
            status.setText(head + " — cached.");
            Onboarding.show(this, head, this::finish);
            return;
        }

        String tail = subscreenConfirmed
                ? "tap Verso on the back screen"
                : "Settings → Subscreen Settings → add Verso, then tap it on the back";
        Toast.makeText(this, head + " — " + tail,
                subscreenConfirmed ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
        finish();
    }

    // ---------- format label ----------

    private static String formatLabel(int mlkitFormat) {
        switch (mlkitFormat) {
            case Barcode.FORMAT_QR_CODE:     return "QR";
            case Barcode.FORMAT_AZTEC:       return "Aztec";
            case Barcode.FORMAT_PDF417:      return "PDF417";
            case Barcode.FORMAT_DATA_MATRIX: return "Data Matrix";
            case Barcode.FORMAT_CODE_128:    return "Code 128";
            case Barcode.FORMAT_CODE_39:     return "Code 39";
            case Barcode.FORMAT_CODE_93:     return "Code 93";
            case Barcode.FORMAT_CODABAR:     return "Codabar";
            case Barcode.FORMAT_EAN_13:      return "EAN-13";
            case Barcode.FORMAT_EAN_8:       return "EAN-8";
            case Barcode.FORMAT_ITF:         return "ITF";
            case Barcode.FORMAT_UPC_A:       return "UPC-A";
            case Barcode.FORMAT_UPC_E:       return "UPC-E";
            default:                         return "";
        }
    }
}
