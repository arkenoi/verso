package com.glanc.verso;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Log;

import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;

import java.util.EnumMap;
import java.util.Map;

/**
 * Re-encodes a decoded barcode payload back to a clean bitmap.
 */
final class CodeRenderer {

    private static final String TAG = "Verso";

    private CodeRenderer() {}

    /** Short human-readable name for an ML Kit barcode format constant. */
    static String formatLabel(int mlkitFormat) {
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

    static Bitmap render(String content, int mlkitFormat, int size) {
        BarcodeFormat fmt = toZxing(mlkitFormat);
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.MARGIN, 1);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");

            int w = size, h = size;
            if (is1d(fmt)) {
                h = Math.max(64, size / 3);
            }

            BitMatrix matrix = new MultiFormatWriter().encode(content, fmt, w, h, hints);
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    bmp.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
                }
            }
            return bmp;
        } catch (WriterException e) {
            Log.e(TAG, "encode failed for format=" + fmt + " payload-len=" + content.length(), e);
            return null;
        }
    }

    private static boolean is1d(BarcodeFormat fmt) {
        return fmt == BarcodeFormat.CODE_128 || fmt == BarcodeFormat.CODE_39
                || fmt == BarcodeFormat.CODE_93 || fmt == BarcodeFormat.CODABAR
                || fmt == BarcodeFormat.EAN_13 || fmt == BarcodeFormat.EAN_8
                || fmt == BarcodeFormat.UPC_A || fmt == BarcodeFormat.UPC_E
                || fmt == BarcodeFormat.ITF;
    }

    private static BarcodeFormat toZxing(int mlkitFormat) {
        switch (mlkitFormat) {
            case Barcode.FORMAT_QR_CODE:      return BarcodeFormat.QR_CODE;
            case Barcode.FORMAT_AZTEC:        return BarcodeFormat.AZTEC;
            case Barcode.FORMAT_PDF417:       return BarcodeFormat.PDF_417;
            case Barcode.FORMAT_DATA_MATRIX:  return BarcodeFormat.DATA_MATRIX;
            case Barcode.FORMAT_CODE_128:     return BarcodeFormat.CODE_128;
            case Barcode.FORMAT_CODE_39:      return BarcodeFormat.CODE_39;
            case Barcode.FORMAT_CODE_93:      return BarcodeFormat.CODE_93;
            case Barcode.FORMAT_CODABAR:      return BarcodeFormat.CODABAR;
            case Barcode.FORMAT_EAN_13:       return BarcodeFormat.EAN_13;
            case Barcode.FORMAT_EAN_8:        return BarcodeFormat.EAN_8;
            case Barcode.FORMAT_ITF:          return BarcodeFormat.ITF;
            case Barcode.FORMAT_UPC_A:        return BarcodeFormat.UPC_A;
            case Barcode.FORMAT_UPC_E:        return BarcodeFormat.UPC_E;
            default:                          return BarcodeFormat.QR_CODE;
        }
    }
}
