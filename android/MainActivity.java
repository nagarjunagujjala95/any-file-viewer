package io.github.nagarjunagujjala95.anyfileviewer;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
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
import java.io.FileNotFoundException;
import java.io.InputStream;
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
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String START = "https://" + HOST + "/index.html";
    private static final String INCOMING = "/__incoming/";
    private static final int PICK_FILES = 7;

    private WebView web;
    private ValueCallback<Uri[]> chooser;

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
}
