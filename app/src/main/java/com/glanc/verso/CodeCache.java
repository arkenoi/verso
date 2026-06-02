package com.glanc.verso;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Disk-backed ring buffer of the most recently rendered codes.
 * Holds up to MAX_ENTRIES total. Adding more prunes the oldest.
 *
 * Each entry is a pair of files under getFilesDir()/codes/:
 *   <ts>_<seq>.png    — the re-rendered bitmap
 *   <ts>_<seq>.meta   — format name on first line, payload on the rest
 */
final class CodeCache {

    private static final String TAG = "Verso";
    private static final String DIR_NAME = "codes";
    static final int MAX_ENTRIES = 25;

    /** A single cached code: image + provenance text + on-disk reference. */
    static final class Entry {
        final Bitmap bitmap;
        final String format;     // e.g., "QR_CODE", "EAN_13" (may be empty)
        final String payload;    // decoded text (may be empty)
        final File pngFile;      // for removal

        Entry(Bitmap bitmap, String format, String payload, File pngFile) {
            this.bitmap = bitmap;
            this.format = format == null ? "" : format;
            this.payload = payload == null ? "" : payload;
            this.pngFile = pngFile;
        }
    }

    private CodeCache() {}

    static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), DIR_NAME);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /**
     * Append a batch to the cache and prune to keep at most MAX_ENTRIES.
     * Returns number successfully written.
     */
    static int addBatch(Context ctx, List<Bitmap> bitmaps, List<String> formats, List<String> payloads) {
        File d = dir(ctx);
        long ts = System.currentTimeMillis();
        int written = 0;
        AtomicInteger seq = new AtomicInteger(0);
        for (int i = 0; i < bitmaps.size(); i++) {
            String stem = String.format("%013d_%03d", ts, seq.getAndIncrement());
            File png = new File(d, stem + ".png");
            File meta = new File(d, stem + ".meta");
            try (FileOutputStream fos = new FileOutputStream(png)) {
                bitmaps.get(i).compress(Bitmap.CompressFormat.PNG, 100, fos);
            } catch (IOException e) {
                Log.e(TAG, "save image failed: " + png.getName(), e);
                continue;
            }
            try (PrintWriter pw = new PrintWriter(meta)) {
                pw.println(i < formats.size() && formats.get(i) != null ? formats.get(i) : "");
                pw.print(i < payloads.size() && payloads.get(i) != null ? payloads.get(i) : "");
            } catch (IOException e) {
                Log.w(TAG, "save meta failed: " + meta.getName(), e);
                // image is still usable without meta — keep it
            }
            written++;
        }
        prune(d);
        return written;
    }

    /**
     * Load all cached entries, newest first.
     */
    static List<Entry> loadAll(Context ctx) {
        File d = dir(ctx);
        File[] pngs = d.listFiles((dir, name) -> name.endsWith(".png"));
        ArrayList<Entry> out = new ArrayList<>();
        if (pngs == null || pngs.length == 0) return out;
        Arrays.sort(pngs, Comparator.comparing(File::getName).reversed()); // newest first
        for (File f : pngs) {
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (b == null) continue;
            String stem = f.getName().substring(0, f.getName().length() - 4);
            File meta = new File(d, stem + ".meta");
            String format = "";
            String payload = "";
            if (meta.exists()) {
                try (BufferedReader br = new BufferedReader(new FileReader(meta))) {
                    String fmt = br.readLine();
                    if (fmt != null) format = fmt;
                    StringBuilder sb = new StringBuilder();
                    String line;
                    boolean first = true;
                    while ((line = br.readLine()) != null) {
                        if (!first) sb.append('\n');
                        sb.append(line);
                        first = false;
                    }
                    payload = sb.toString();
                } catch (IOException e) {
                    Log.w(TAG, "read meta failed: " + meta.getName(), e);
                }
            }
            out.add(new Entry(b, format, payload, f));
        }
        return out;
    }

    /** Delete one entry's files. Safe to call with stale Entry — no-op if file gone. */
    static boolean remove(Entry e) {
        if (e == null || e.pngFile == null) return false;
        boolean okPng = e.pngFile.delete();
        File parent = e.pngFile.getParentFile();
        if (parent != null) {
            String name = e.pngFile.getName();
            File meta = new File(parent, name.substring(0, name.length() - 4) + ".meta");
            meta.delete();
        }
        return okPng;
    }

    static void clear(Context ctx) {
        File d = dir(ctx);
        File[] files = d.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.delete()) Log.w(TAG, "could not delete " + f.getName());
        }
    }

    /** Delete oldest entries (by filename) until we're at MAX_ENTRIES or below. */
    private static void prune(File d) {
        File[] pngs = d.listFiles((dir, name) -> name.endsWith(".png"));
        if (pngs == null || pngs.length <= MAX_ENTRIES) return;
        Arrays.sort(pngs, Comparator.comparing(File::getName)); // oldest first
        int toDelete = pngs.length - MAX_ENTRIES;
        for (int i = 0; i < toDelete; i++) {
            String stem = pngs[i].getName().substring(0, pngs[i].getName().length() - 4);
            File meta = new File(d, stem + ".meta");
            pngs[i].delete();
            meta.delete();
        }
    }
}
