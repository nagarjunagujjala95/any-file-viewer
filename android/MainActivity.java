package io.github.nagarjunagujjala95.anyfileviewer;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/**
 * Any File Viewer for Android.
 *
 * Shows the same viewer page that is stored inside the app (assets/www), so it works with no internet.
 * The app asks for no permissions and cannot reach the network: every request that is not for the
 * app's own stored files is refused.
 *
 * Files arrive in three ways: "Open with" (ACTION_VIEW), Share (ACTION_SEND), and the Open files button.
 * Files leave in two ways: Save (the person picks where) and Share (to another app).
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String START = "https://" + HOST + "/index.html";
    private static final String INCOMING = "/__incoming/";
    private static final int PICK_FILES = 7;
    private static final int SAVE_FILE = 8;
    private static final String FILES = "io.github.nagarjunagujjala95.anyfileviewer.files";

    private WebView web;
    private ValueCallback<Uri[]> chooser;
    private File toSave;

    /** Files handed to the app by other apps, by number. The page fetches each one by its number. */
    private final Map<Integer, Uri> incoming = new HashMap<Integer, Uri>();
    private final ArrayList<Integer> waiting = new ArrayList<Integer>();
    private int nextId = 1;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF0B6B59);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setSupportZoom(false);

        web.addJavascriptInterface(new Host(), "AndroidHost");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());

        if (state == null) collect(getIntent());
        web.loadUrl(START);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (collect(intent)) web.evaluateJavascript("window.afvIncoming && window.afvIncoming()", null);
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }

    /** Notes the files that came with an "Open with" or Share request. */
    private boolean collect(Intent intent) {
        if (intent == null) return false;
        String action = intent.getAction();
        ArrayList<Uri> found = new ArrayList<Uri>();
        if (Intent.ACTION_VIEW.equals(action)) {
            if (intent.getData() != null) found.add(intent.getData());
        } else if (Intent.ACTION_SEND.equals(action)) {
            Uri one = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (one != null) found.add(one);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> many = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (many != null) for (Uri u : many) if (u != null) found.add(u);
        }
        synchronized (incoming) {
            for (Uri u : found) {
                incoming.put(nextId, u);
                waiting.add(nextId);
                nextId++;
            }
        }
        return !found.isEmpty();
    }

    private String nameOf(Uri u) {
        String name = null;
        if ("content".equals(u.getScheme())) {
            Cursor c = null;
            try {
                c = getContentResolver().query(u, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null);
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Exception e) {
                name = null;
            } finally {
                if (c != null) c.close();
            }
        }
        if (name == null || name.length() == 0) name = u.getLastPathSegment();
        return name == null || name.length() == 0 ? "File" : name;
    }

    private static String typeOf(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".js")) return "text/javascript";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".css")) return "text/css";
        if (path.endsWith(".webmanifest") || path.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    private static WebResourceResponse reply(int code, String phrase, String type, InputStream body) {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Cache-Control", "no-store");
        boolean text = type.startsWith("text/") || type.equals("application/json");
        return new WebResourceResponse(type, text ? "utf-8" : null, code, phrase, headers, body);
    }

    private static WebResourceResponse refuse(int code, String phrase) {
        return reply(code, phrase, "text/plain", new ByteArrayInputStream(new byte[0]));
    }

    /** What the page may call: the list of files that are waiting to be shown. */
    private class Host {
        @JavascriptInterface
        public String pending() {
            ArrayList<Integer> ids;
            synchronized (incoming) {
                ids = new ArrayList<Integer>(waiting);
                waiting.clear();
            }
            JSONArray out = new JSONArray();
            for (Integer id : ids) {
                Uri u;
                synchronized (incoming) { u = incoming.get(id); }
                if (u == null) continue;
                try {
                    String type = getContentResolver().getType(u);
                    JSONObject o = new JSONObject();
                    o.put("id", id.intValue());
                    o.put("name", nameOf(u));
                    o.put("type", type == null ? "" : type);
                    out.put(o);
                } catch (Exception e) {
                    // a file that cannot be described is skipped
                }
            }
            return out.toString();
        }

        /** The page hands over a file to save. The person then picks the folder and the name. */
        @JavascriptInterface
        public void save(final String name, final String type, String base64) {
            final File f = keep(name, base64);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (f == null) { tell("Could not prepare the file."); return; }
                    toSave = f;
                    Intent make = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    make.addCategory(Intent.CATEGORY_OPENABLE);
                    make.setType(type == null || type.length() == 0 ? "application/octet-stream" : type);
                    make.putExtra(Intent.EXTRA_TITLE, name);
                    try {
                        startActivityForResult(make, SAVE_FILE);
                    } catch (Exception e) {
                        tell("This phone has no app for choosing where to save.");
                    }
                }
            });
        }

        /** The page hands over a file to send to another app. */
        @JavascriptInterface
        public void share(final String name, final String type, String base64) {
            final File f = keep(name, base64);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (f == null) { tell("Could not prepare the file."); return; }
                    Uri u = new Uri.Builder().scheme("content").authority(FILES).appendPath(f.getName()).build();
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType(type == null || type.length() == 0 ? "application/octet-stream" : type);
                    send.putExtra(Intent.EXTRA_STREAM, u);
                    send.setClipData(ClipData.newRawUri(name, u));
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        startActivity(Intent.createChooser(send, "Share " + name));
                    } catch (Exception e) {
                        tell("No app on this phone can receive this file.");
                    }
                }
            });
        }
    }

    /** Writes a file from the page into the app's own temporary folder. */
    private File keep(String name, String base64) {
        try {
            File dir = new File(getCacheDir(), "out");
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            File[] old = dir.listFiles();
            if (old != null) for (File o : old) if (System.currentTimeMillis() - o.lastModified() > 3600000L) o.delete();
            String safe = name == null ? "" : name.replace('/', '_').replace(':', '_');
            if (safe.length() == 0 || safe.startsWith(".")) safe = "file" + safe;
            File f = new File(dir, safe);
            FileOutputStream out = new FileOutputStream(f);
            try {
                out.write(Base64.decode(base64, Base64.DEFAULT));
            } finally {
                out.close();
            }
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    /** Shows a short message in the page. */
    private void tell(String message) {
        web.evaluateJavascript("window.afvNotice && window.afvNotice(" + JSONObject.quote(message) + ")", null);
    }

    private class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            String scheme = u.getScheme();
            if (!"https".equals(scheme) && !"http".equals(scheme)) return null;   // data: and similar never leave the phone
            if (!HOST.equals(u.getHost())) return refuse(403, "Blocked");            // nothing is fetched from the internet
            String path = u.getPath();
            if (path == null || path.length() < 2) path = "/index.html";
            try {
                if (path.startsWith(INCOMING)) {
                    Uri source;
                    synchronized (incoming) { source = incoming.get(Integer.parseInt(path.substring(INCOMING.length()))); }
                    if (source == null) throw new FileNotFoundException(path);
                    InputStream in = getContentResolver().openInputStream(source);
                    if (in == null) throw new FileNotFoundException(path);
                    return reply(200, "OK", "application/octet-stream", in);
                }
                if (path.contains("..")) return refuse(404, "Not Found");
                return reply(200, "OK", typeOf(path), getAssets().open("www" + path));
            } catch (Exception e) {
                return refuse(404, "Not Found");
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            if (HOST.equals(u.getHost())) return false;
            String scheme = u.getScheme();
            if (request.hasGesture() && ("https".equals(scheme) || "http".equals(scheme) || "mailto".equals(scheme))) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));     // a link the person tapped opens in their browser
                } catch (Exception e) {
                    // no app can open it: stay where we are
                }
            }
            return true;
        }
    }

    private class Chrome extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (chooser != null) chooser.onReceiveValue(null);
            chooser = callback;
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");
            pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try {
                startActivityForResult(pick, PICK_FILES);
            } catch (Exception e) {
                chooser.onReceiveValue(null);
                chooser = null;
            }
            return true;
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == SAVE_FILE) {
            File source = toSave;
            toSave = null;
            if (result != RESULT_OK || data == null || data.getData() == null || source == null) return;
            try {
                InputStream in = new FileInputStream(source);
                try {
                    OutputStream out = getContentResolver().openOutputStream(data.getData());
                    if (out == null) throw new FileNotFoundException();
                    try {
                        byte[] buffer = new byte[65536];
                        int n;
                        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                    } finally {
                        out.close();
                    }
                } finally {
                    in.close();
                }
                tell("Saved.");
            } catch (Exception e) {
                tell("Could not save the file there.");
            }
            return;
        }
        if (request != PICK_FILES || chooser == null) return;
        Uri[] picked = null;
        if (result == RESULT_OK && data != null) {
            ClipData clip = data.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                picked = new Uri[clip.getItemCount()];
                for (int i = 0; i < picked.length; i++) picked[i] = clip.getItemAt(i).getUri();
            } else if (data.getData() != null) {
                picked = new Uri[] { data.getData() };
            }
        }
        chooser.onReceiveValue(picked);
        chooser = null;
    }

    /** Lets another app read a file that the person chose to share, and nothing else. */
    public static class OutProvider extends ContentProvider {
        private File find(Uri uri) throws FileNotFoundException {
            String name = uri.getLastPathSegment();
            if (name == null || name.contains("/") || name.contains("..")) throw new FileNotFoundException();
            File f = new File(new File(getContext().getCacheDir(), "out"), name);
            if (!f.isFile()) throw new FileNotFoundException(name);
            return f;
        }

        @Override
        public boolean onCreate() {
            return true;
        }

        @Override
        public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
            String[] columns = projection == null ? new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE } : projection;
            MatrixCursor c = new MatrixCursor(columns);
            try {
                File f = find(uri);
                Object[] row = new Object[columns.length];
                for (int i = 0; i < columns.length; i++) {
                    if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) row[i] = f.getName();
                    else if (OpenableColumns.SIZE.equals(columns[i])) row[i] = Long.valueOf(f.length());
                }
                c.addRow(row);
            } catch (Exception e) {
                // no such file: an empty answer
            }
            return c;
        }

        @Override
        public String getType(Uri uri) {
            String type = URLConnection.guessContentTypeFromName(uri.getLastPathSegment());
            return type == null ? "application/octet-stream" : type;
        }

        @Override
        public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            return ParcelFileDescriptor.open(find(uri), ParcelFileDescriptor.MODE_READ_ONLY);
        }

        @Override
        public Uri insert(Uri uri, ContentValues values) {
            return null;
        }

        @Override
        public int delete(Uri uri, String selection, String[] args) {
            return 0;
        }

        @Override
        public int update(Uri uri, ContentValues values, String selection, String[] args) {
            return 0;
        }
    }
}
