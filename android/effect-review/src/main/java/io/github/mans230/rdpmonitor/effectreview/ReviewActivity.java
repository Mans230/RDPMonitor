package io.github.mans230.rdpmonitor.effectreview;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

public final class ReviewActivity extends Activity {
    private static final String DOMAIN = "appassets.androidplatform.net";
    private static final String ENTRY = "https://" + DOMAIN + "/index.html";
    private static final String POLICY = "default-src 'none'; script-src 'self'; "
            + "style-src 'self' 'unsafe-inline'; base-uri 'none'; form-action 'none'";
    private WebView webView;

    @Override
    @SuppressLint("SetJavaScriptEnabled")
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        webView.setBackgroundColor(Color.rgb(17, 17, 18));
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setAllowFileAccess(false);
        webView.getSettings().setAllowContentAccess(false);
        webView.getSettings().setBlockNetworkLoads(true);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return serveAsset(request);
            }
        });

        ViewGroup container = new android.widget.FrameLayout(this);
        container.setBackgroundColor(Color.rgb(17, 17, 18));
        container.setFitsSystemWindows(true);
        container.addView(webView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(container);
        webView.loadUrl(ENTRY);
    }

    private WebResourceResponse serveAsset(WebResourceRequest request) {
        Uri uri = request.getUrl();
        String path = uri.getEncodedPath();
        if (!"GET".equals(request.getMethod()) || !"https".equals(uri.getScheme())
                || !DOMAIN.equals(uri.getEncodedAuthority()) || path == null || uri.getEncodedQuery() != null) {
            return unavailable(403, "Forbidden");
        }

        String type;
        if (path.equals("/index.html")) {
            type = "text/html";
        } else if (path.matches("/assets/[A-Za-z0-9_-]+\\.js")) {
            type = "text/javascript";
        } else if (path.matches("/assets/[A-Za-z0-9_-]+\\.css")) {
            type = "text/css";
        } else {
            return unavailable(404, "Not Found");
        }

        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("Content-Security-Policy", POLICY);
            headers.put("X-Content-Type-Options", "nosniff");
            return new WebResourceResponse(type, "UTF-8", 200, "OK",
                    headers,
                    getAssets().open(path.substring(1)));
        } catch (IOException exception) {
            return unavailable(404, "Not Found");
        }
    }

    private static WebResourceResponse unavailable(int status, String reason) {
        return new WebResourceResponse("text/plain", "UTF-8", status, reason,
                java.util.Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
    }

    @Override
    protected void onDestroy() {
        ((ViewGroup) webView.getParent()).removeView(webView);
        webView.destroy();
        super.onDestroy();
    }
}
