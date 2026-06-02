package com.glanc.verso;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import com.google.mlkit.vision.barcode.common.Barcode;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Reads an Apple PassKit (.pkpass) bundle and pulls the embedded barcode(s)
 * out of pass.json. Bundle is a ZIP; pass.json lives at the root.
 *
 * pass.json structure (Apple PassKit spec):
 *   - "barcodes": [{ "format": "PKBarcodeFormatQR", "message": "...", "altText": "..." }]
 *     (the array form, preferred since iOS 9 — multiple formats allowed)
 *   - "barcode":  { same shape }     (legacy, single barcode, still emitted by some issuers)
 *
 * format values map cleanly to ML Kit / ZXing formats.
 */
final class PkPassExtractor {

    private static final String TAG = "Verso";

    // Real pass.json files are <50 KB. 1 MB ceiling guards against zip bombs
    // (a small compressed entry that inflates to gigabytes).
    private static final int MAX_PASS_JSON_BYTES = 1024 * 1024;

    private PkPassExtractor() {}

    /** Extract barcodes from a .pkpass content URI. Returns empty on any error. */
    static List<WalletExtractor.Code> extract(Context ctx, Uri uri) {
        String passJson = readPassJson(ctx, uri);
        if (passJson == null) return Collections.emptyList();

        try {
            JSONObject root = new JSONObject(passJson);
            List<WalletExtractor.Code> out = new ArrayList<>();

            JSONArray arr = root.optJSONArray("barcodes");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    addOne(arr.optJSONObject(i), out);
                }
            }
            // Legacy single-barcode field. Only fall back if "barcodes" was empty/missing
            // (when both are present, the array is the source of truth per spec).
            if (out.isEmpty()) {
                addOne(root.optJSONObject("barcode"), out);
            }
            return out;
        } catch (Exception e) {
            Log.w(TAG, "pkpass JSON parse failed", e);
            return Collections.emptyList();
        }
    }

    private static void addOne(JSONObject b, List<WalletExtractor.Code> out) {
        if (b == null) return;
        String fmt = b.optString("format", "");
        String message = b.optString("message", "");
        if (message.isEmpty()) return;
        int mlkit = mapFormat(fmt);
        if (mlkit == -1) {
            Log.w(TAG, "pkpass: unsupported format " + fmt);
            return;
        }
        out.add(new WalletExtractor.Code(mlkit, message, b.optString("altText", "")));
    }

    private static String readPassJson(Context ctx, Uri uri) {
        try (InputStream is = ctx.getContentResolver().openInputStream(uri);
             ZipInputStream zip = new ZipInputStream(is)) {
            ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = zip.getNextEntry()) != null) {
                if ("pass.json".equals(e.getName())) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    int n;
                    int total = 0;
                    while ((n = zip.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_PASS_JSON_BYTES) {
                            Log.w(TAG, "pass.json exceeded "
                                    + MAX_PASS_JSON_BYTES + " bytes (suspected zip bomb)");
                            return null;
                        }
                        baos.write(buf, 0, n);
                    }
                    return baos.toString(StandardCharsets.UTF_8.name());
                }
                zip.closeEntry();
            }
        } catch (IOException e) {
            Log.w(TAG, "pkpass read failed", e);
        }
        return null;
    }

    private static int mapFormat(String pkFormat) {
        switch (pkFormat) {
            case "PKBarcodeFormatQR":     return Barcode.FORMAT_QR_CODE;
            case "PKBarcodeFormatPDF417": return Barcode.FORMAT_PDF417;
            case "PKBarcodeFormatAztec":  return Barcode.FORMAT_AZTEC;
            case "PKBarcodeFormatCode128":return Barcode.FORMAT_CODE_128;
            default:                      return -1;
        }
    }
}
