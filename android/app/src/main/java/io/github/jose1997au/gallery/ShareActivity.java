package io.github.jose1997au.gallery;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * "Share > Night Gallery" from another app: saves the files into the gallery folder and closes, so you stay where you
 * were. If the app can't change the folder yet, it hands the files to the app, which asks for that permission first.
 */
public class ShareActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        final List<Uri> uris = Importer.shared(getIntent());
        if (uris.isEmpty()) {
            finish();
            return;
        }
        String t = getSharedPreferences("app", MODE_PRIVATE).getString("tree", null);
        if (t == null || !Importer.canWrite(this, Uri.parse(t))) {
            Intent i = new Intent(this, MainActivity.class);
            i.setAction(Intent.ACTION_SEND_MULTIPLE);
            i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(uris));
            ClipData clip = null;
            for (Uri u : uris) {
                if (clip == null) clip = ClipData.newRawUri("", u);
                else clip.addItem(new ClipData.Item(u));
            }
            i.setClipData(clip);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(i);
            } catch (Exception ignored) {
            }
            finish();
            return;
        }
        final Uri tree = Uri.parse(t);
        new Thread(() -> {
            JSONObject r = Importer.copyIn(this, tree, uris, false);
            int n = r.optInt("added");
            runOnUiThread(() -> {
                Toast.makeText(getApplicationContext(), n == 0 ? "Couldn't save that to Night Gallery" : n == 1 ? "Saved to Night Gallery" : n + " files saved to Night Gallery", Toast.LENGTH_SHORT).show();
                finish();
            });
        }).start();
    }
}
