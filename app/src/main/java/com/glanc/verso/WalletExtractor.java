package com.glanc.verso;

import android.util.Base64;
import android.util.Log;

import com.google.mlkit.vision.barcode.common.Barcode;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pulls embedded barcode payloads out of a Google Wallet "Add to Wallet" link:
 *
 *   https://pay.google.com/gp/v/save/&lt;JWT&gt;
 *
 * The JWT's payload segment is unsigned-decoded as base64url-JSON and walked
 * recursively. Any object that exposes a {type, value} pair recognizable as a
 * supported barcode format is returned. Walks all pass-object subtypes
 * (generic, loyalty, transit, boarding, etc.) without hard-coding the path,
 * because they all share the {@code barcode} field shape.
 *
 * No signature verification — we only want to recover the embedded payload.
 */
final class WalletExtractor {

    private static final String TAG = "Verso";

    // Bounds against adversarial input.
    // Real Wallet JWTs are <2 KB. 32 KB is a generous ceiling; anything larger is
    // almost certainly an attempt to consume memory in the base64/JSON decoder.
    private static final int MAX_JWT_LEN = 32 * 1024;
    // JSON nesting depth limit — protects walk() from stack-blowing input.
    private static final int MAX_JSON_DEPTH = 32;

    static final class Code {
        final int mlkitFormat;
        final String value;
        final String label; // optional alternateText

        Code(int fmt, String value, String label) {
            this.mlkitFormat = fmt;
            this.value = value;
            this.label = label == null ? "" : label;
        }
    }

    private WalletExtractor() {}

    /** Returns embedded codes, or an empty list if not a wallet link or extraction fails. */
    static List<Code> tryExtract(String text) {
        if (text == null) return Collections.emptyList();
        String jwt = findJwt(text);
        if (jwt == null) return Collections.emptyList();
        if (jwt.length() > MAX_JWT_LEN) {
            Log.w(TAG, "wallet JWT exceeds " + MAX_JWT_LEN + " bytes, ignoring");
            return Collections.emptyList();
        }

        String[] parts = jwt.split("\\.");
        if (parts.length < 2) return Collections.emptyList();

        String json;
        try {
            byte[] decoded = Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            json = new String(decoded, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "wallet JWT payload not base64url", e);
            return Collections.emptyList();
        }

        List<Code> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            walk(root, out, 0);
        } catch (JSONException e) {
            Log.w(TAG, "wallet JWT payload not JSON", e);
            return Collections.emptyList();
        } catch (StackOverflowError e) {
            // Defense-in-depth — the explicit depth check in walk() should prevent this.
            Log.w(TAG, "wallet JWT JSON too deeply nested", e);
            return Collections.emptyList();
        }
        return out;
    }

    /** Find a JWT in the shared text. Accepts a full wallet URL or a bare JWT. */
    private static String findJwt(String text) {
        // Standard Add-to-Wallet URL
        Matcher m = Pattern.compile(
                "pay\\.google\\.com/gp/v/save/([A-Za-z0-9_\\-]+\\.[A-Za-z0-9_\\-]+\\.[A-Za-z0-9_\\-]+)"
        ).matcher(text);
        if (m.find()) return m.group(1);

        // Bare JWT, three base64url segments
        m = Pattern.compile(
                "\\b([A-Za-z0-9_\\-]{16,}\\.[A-Za-z0-9_\\-]{32,}\\.[A-Za-z0-9_\\-]{16,})\\b"
        ).matcher(text);
        if (m.find()) return m.group(1);

        return null;
    }

    /** Walk the JSON looking for any {type, value} pair that maps to a known format. */
    private static void walk(Object node, List<Code> out, int depth) {
        if (depth > MAX_JSON_DEPTH) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            // Candidate: object with both "type" and "value"
            String type = obj.optString("type", "");
            String value = obj.optString("value", "");
            if (!type.isEmpty() && !value.isEmpty()) {
                int fmt = mapFormat(type);
                if (fmt != -1) {
                    out.add(new Code(fmt, value, obj.optString("alternateText", "")));
                }
            }
            for (Iterator<String> it = obj.keys(); it.hasNext(); ) {
                walk(obj.opt(it.next()), out, depth + 1);
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                walk(arr.opt(i), out, depth + 1);
            }
        }
    }

    /** Map a wallet barcode type string to an ML Kit format. -1 = unknown. */
    private static int mapFormat(String t) {
        String n = t.toUpperCase().replace("_", "").replace("-", "");
        switch (n) {
            case "QRCODE":              return Barcode.FORMAT_QR_CODE;
            case "PDF417":              return Barcode.FORMAT_PDF417;
            case "AZTEC":               return Barcode.FORMAT_AZTEC;
            case "CODE128":             return Barcode.FORMAT_CODE_128;
            case "CODE39":              return Barcode.FORMAT_CODE_39;
            case "CODE93":              return Barcode.FORMAT_CODE_93;
            case "DATAMATRIX":          return Barcode.FORMAT_DATA_MATRIX;
            case "EAN13":               return Barcode.FORMAT_EAN_13;
            case "EAN8":                return Barcode.FORMAT_EAN_8;
            case "CODABAR":             return Barcode.FORMAT_CODABAR;
            case "UPCA":                return Barcode.FORMAT_UPC_A;
            case "UPCE":                return Barcode.FORMAT_UPC_E;
            case "ITF":
            case "ITF14":
            case "INTERLEAVED2OF5":     return Barcode.FORMAT_ITF;
            default:                    return -1;
        }
    }
}
