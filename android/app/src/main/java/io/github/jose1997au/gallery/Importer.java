package io.github.jose1997au.gallery;

import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Parcelable;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Copies (or moves) pictures and videos from anywhere on the phone into the top of the gallery folder. */
final class Importer {
    private Importer() {
    }

    static boolean canWrite(Context ctx, Uri tree) {
        for (UriPermission p : ctx.getContentResolver().getPersistedUriPermissions()) {
            if (p.getUri().equals(tree) && p.isWritePermission()) return true;
        }
        return false;
    }

    /** The files another app shared (one or several). */
    @SuppressWarnings("deprecation")
    static List<Uri> shared(Intent i) {
        List<Uri> out = new ArrayList<>();
        if (i == null || i.getAction() == null) return out;
        try {
            if (Intent.ACTION_SEND.equals(i.getAction())) {
                Parcelable p = i.getParcelableExtra(Intent.EXTRA_STREAM);
                if (p instanceof Uri) out.add((Uri) p);
            } else if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
                ArrayList<Parcelable> list = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (list != null) for (Parcelable p : list) if (p instanceof Uri) out.add((Uri) p);
            }
        } catch (Exception ignored) {
        }
        if (out.isEmpty() && i.getClipData() != null) {
            for (int k = 0; k < i.getClipData().getItemCount(); k++) {
                Uri u = i.getClipData().getItemAt(k).getUri();
                if (u != null) out.add(u);
            }
        }
        return out;
    }

    static String name(Context ctx, Uri u) {
        try (Cursor c = ctx.getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Exception ignored) {
        }
        String last = u.getLastPathSegment();
        return last != null ? last.substring(last.lastIndexOf('/') + 1) : "file";
    }

    /** Answers {added, removed, failed}. With move, each original is deleted after it's been copied. */
    static JSONObject copyIn(Context ctx, Uri tree, List<Uri> uris, boolean move) {
        int added = 0, removed = 0, failed = 0;
        try {
            Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            for (Uri u : uris) {
                Uri made = null;
                try {
                    String name = name(ctx, u), mime = ctx.getContentResolver().getType(u);
                    String ext = name.lastIndexOf('.') > 0 ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
                    if (mime == null || mime.equals("application/octet-stream")) mime = MainActivity.MIME.get(ext);
                    if (mime == null || !(mime.startsWith("image/") || mime.startsWith("video/"))) {
                        failed++;
                        continue;
                    }
                    if (!MainActivity.MIME.containsKey(ext)) {   // the gallery goes by extension, so give it a proper one
                        String e = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
                        name = name + "." + (e != null ? e : mime.startsWith("video/") ? "mp4" : "jpg");
                    }
                    made = DocumentsContract.createDocument(ctx.getContentResolver(), root, mime, name);
                    if (made == null) {
                        failed++;
                        continue;
                    }
                    try (InputStream in = ctx.getContentResolver().openInputStream(u); OutputStream out = ctx.getContentResolver().openOutputStream(made)) {
                        if (in == null || out == null) throw new java.io.IOException("can't read the file");
                        byte[] buf = new byte[1 << 16];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    added++;
                    made = null;
                    if (move) {
                        try {
                            boolean gone = DocumentsContract.isDocumentUri(ctx, u) ? DocumentsContract.deleteDocument(ctx.getContentResolver(), u) : ctx.getContentResolver().delete(u, null, null) > 0;
                            if (gone) removed++;
                        } catch (Exception ignored) {   // the app the file came from doesn't allow deleting: the copy stays there
                        }
                    }
                } catch (Exception e) {
                    failed++;
                    if (made != null) {   // don't leave half a file behind
                        try {
                            DocumentsContract.deleteDocument(ctx.getContentResolver(), made);
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        } catch (Exception e) {
            failed += Math.max(0, uris.size() - added - failed);
        }
        try {
            return new JSONObject().put("added", added).put("removed", removed).put("failed", failed);
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
