package uk.myiptv.app;

import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Shows the IPTV page in a WebView. The page believes it is talking to a small web server;
 * here every request to appassets.local is answered in-process:
 *   /            the page from assets
 *   /lib/...     player libraries from assets
 *   /register    allow a provider host
 *   /x?u=<b64>   relay to the provider (adds no CORS problems, rewrites HLS playlists)
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.local";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";

    private WebView web;
    private final Set<String> allowed = Collections.synchronizedSet(new HashSet<String>());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0d0f12"));
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (!HOST.equals(u.getHost())) {
                    return null; // e.g. channel logos / posters load straight from the provider
                }
                try {
                    return handle(request, u);
                } catch (Exception e) {
                    return text(502, "Error: " + e.getMessage());
                }
            }
        });
        web.loadUrl("http://" + HOST + "/");
    }

    /* ---------- request handling ---------- */

    private WebResourceResponse handle(WebResourceRequest req, Uri u) throws IOException {
        String path = u.getPath() == null ? "/" : u.getPath();
        if (path.equals("/") || path.equals("/index.html")) {
            return asset("index.html", "text/html");
        }
        if (path.equals("/lib/hls.min.js")) return asset("lib/hls.min.js", "application/javascript");
        if (path.equals("/lib/mpegts.js")) return asset("lib/mpegts.js", "application/javascript");
        if (path.equals("/config")) return text(404, "none");
        if (path.equals("/register")) {
            String server = u.getQueryParameter("server");
            if (server == null) return text(400, "missing");
            URL su = new URL(server);
            if (!su.getProtocol().equals("http") && !su.getProtocol().equals("https")) return text(400, "bad");
            allowed.add(key(su));
            return text(200, "ok");
        }
        if (path.equals("/x")) {
            String b64 = u.getQueryParameter("u");
            if (b64 == null) return text(400, "missing");
            String target = new String(android.util.Base64.decode(b64,
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP),
                    StandardCharsets.UTF_8);
            return relay(req, target, 0);
        }
        return text(404, "Not found");
    }

    private static String key(URL u) {
        int port = u.getPort() == -1 ? u.getDefaultPort() : u.getPort();
        return u.getHost().toLowerCase() + ":" + port;
    }

    private WebResourceResponse relay(WebResourceRequest req, String target, int hops) throws IOException {
        URL url = new URL(target);
        if (!url.getProtocol().equals("http") && !url.getProtocol().equals("https")) return text(400, "bad protocol");
        if (!allowed.contains(key(url))) return text(403, "Host not registered: " + key(url));

        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "*/*");
        String range = req.getRequestHeaders().get("Range");
        if (range != null) c.setRequestProperty("Range", range);

        int sc = c.getResponseCode();
        if (sc >= 300 && sc < 400) {
            String loc = c.getHeaderField("Location");
            c.disconnect();
            if (loc == null || hops >= 5) return text(508, "Too many redirects");
            URL next = new URL(url, loc);
            allowed.add(key(next));
            return relay(req, next.toString(), hops + 1);
        }

        String ct = c.getContentType() == null ? "" : c.getContentType();
        String mime = ct.contains(";") ? ct.substring(0, ct.indexOf(';')).trim() : ct.trim();
        InputStream in = sc >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) in = new ByteArrayInputStream(new byte[0]);
        String reason = c.getResponseMessage();
        if (reason == null || reason.isEmpty()) reason = "OK";

        boolean playlist = url.getPath().toLowerCase().endsWith(".m3u8") || ct.toLowerCase().contains("mpegurl");
        if (playlist && sc == 200) {
            String body = new String(readAll(in), StandardCharsets.UTF_8);
            c.disconnect();
            String out = rewritePlaylist(body, url);
            return new WebResourceResponse("application/vnd.apple.mpegurl", "utf-8", 200, "OK",
                    noCache(), new ByteArrayInputStream(out.getBytes(StandardCharsets.UTF_8)));
        }

        Map<String, String> h = noCache();
        String cr = c.getHeaderField("Content-Range");
        if (cr != null) h.put("Content-Range", cr);
        String ar = c.getHeaderField("Accept-Ranges");
        if (ar != null) h.put("Accept-Ranges", ar);
        String cl = c.getHeaderField("Content-Length");
        if (cl != null) h.put("Content-Length", cl);

        final HttpURLConnection conn = c;
        InputStream closing = new FilterInputStream(in) {
            @Override
            public void close() throws IOException {
                try { super.close(); } finally { conn.disconnect(); }
            }
        };
        return new WebResourceResponse(mime.isEmpty() ? "application/octet-stream" : mime, null,
                sc, reason, h, closing);
    }

    private String rewritePlaylist(String text, URL base) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\r?\n", -1)) {
            if (line.trim().isEmpty()) {
                sb.append(line).append('\n');
            } else if (line.startsWith("#")) {
                sb.append(rewriteUriAttr(line, base)).append('\n');
            } else {
                sb.append(proxied(line.trim(), base)).append('\n');
            }
        }
        return sb.toString();
    }

    private String rewriteUriAttr(String line, URL base) throws IOException {
        int i = line.indexOf("URI=\"");
        if (i < 0) return line;
        int start = i + 5;
        int end = line.indexOf('"', start);
        if (end < 0) return line;
        String ref = line.substring(start, end);
        return line.substring(0, start) + proxied(ref, base) + line.substring(end);
    }

    private String proxied(String ref, URL base) throws IOException {
        URL abs = new URL(base, ref);
        allowed.add(key(abs));
        String b64 = android.util.Base64.encodeToString(abs.toString().getBytes(StandardCharsets.UTF_8),
                android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
        return "/x?u=" + b64;
    }

    /* ---------- helpers ---------- */

    private static Map<String, String> noCache() {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Cache-Control", "no-store");
        return h;
    }

    private WebResourceResponse asset(String name, String mime) throws IOException {
        InputStream in = getAssets().open(name);
        return new WebResourceResponse(mime, "utf-8", 200, "OK", noCache(), in);
    }

    private static WebResourceResponse text(int code, String body) {
        return new WebResourceResponse("text/plain", "utf-8", code, code == 200 ? "OK" : "Error",
                noCache(), new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    /* ---------- lifecycle ---------- */

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(function(){return window.__back?window.__back():false})()",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if (!"true".equals(value)) finish();
                    }
                });
    }

    @Override
    protected void onPause() {
        super.onPause();
        web.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
    }

    @Override
    protected void onDestroy() {
        web.destroy();
        super.onDestroy();
    }
}
