package com.kuanjian.bilitube;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * BiliTube: YouTube-style Bilibili client.
 * The UI is the same single-page app as the desktop version, served
 * by a tiny HTTP server inside the app (see MiniServer), which also
 * proxies Bilibili APIs and the video stream on-device.
 */
public class MainActivity extends Activity {
    private WebView webView;
    private BiliApi api;
    private MiniServer server;
    private FrameLayout root;
    private LinearLayout loginOverlay;
    private WebView loginWebView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable cookiePoll;
    private View customView;
    private WebChromeClient.CustomViewCallback customCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        api = new BiliApi(this);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0f0f0f"));
        root = new FrameLayout(this);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            android.graphics.Rect rect = new android.graphics.Rect();
            root.getWindowVisibleDisplayFrame(rect);
            int screenH = root.getRootView().getHeight();
            int kb = screenH - rect.bottom;
            float density = getResources().getDisplayMetrics().density;
            int cssPx = kb > 200 ? Math.round(kb / density) : 0;
            webView.evaluateJavascript(
                    "window.__kbHeight&&window.__kbHeight(" + cssPx + ")",
                    null);
        });
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int ime = 0;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                ime = insets.getInsets(
                        WindowInsets.Type.ime()).bottom;
            } else {
                ime = insets.getSystemWindowInsetBottom();
            }
            float density = getResources().getDisplayMetrics().density;
            int cssPx = Math.round(ime / density);
            webView.evaluateJavascript(
                    "window.__kbHeight&&window.__kbHeight(" + cssPx + ")",
                    null);
            return insets;
        });
        CookieManager.getInstance().setAcceptCookie(true);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setUserAgentString(s.getUserAgentString() + " BiliTube/1.0");
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new Bridge(), "AndroidApp");
        webView.setWebViewClient(new Client());
        webView.setWebChromeClient(new Chrome());
        server = new MiniServer(this, api);
        try {
            int port = server.start();
            webView.loadUrl("http://127.0.0.1:" + port + "/?tv=1");
        } catch (Exception e) {
            Toast.makeText(this, "本地服务启动失败", Toast.LENGTH_LONG).show();
        }
    }

    public class Bridge {
        @JavascriptInterface
        public void downloadImage(String url) {
            runOnUiThread(() -> {
                try {
                    android.app.DownloadManager dm =
                            (android.app.DownloadManager)
                                    getSystemService(DOWNLOAD_SERVICE);
                    String name = "bilitube_" + System.currentTimeMillis()
                            + ".jpg";
                    android.app.DownloadManager.Request req =
                            new android.app.DownloadManager.Request(
                                    Uri.parse(url));
                    req.setNotificationVisibility(
                            android.app.DownloadManager.Request
                                    .VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    req.setDestinationInExternalPublicDir(
                            android.os.Environment.DIRECTORY_PICTURES,
                            "BiliTube/" + name);
                    req.addRequestHeader("Referer",
                            "https://www.bilibili.com/");
                    dm.enqueue(req);
                    Toast.makeText(MainActivity.this, "图片下载中",
                            Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "下载失败",
                            Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void openExternal(String url) {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "打不开链接",
                            Toast.LENGTH_SHORT).show();
                }
            });
        }

        /** Open Bilibili's own login page in an overlay WebView. */
        @JavascriptInterface
        public void openLogin() {
            runOnUiThread(() -> showLogin());
        }

        @JavascriptInterface
        public void clearLoginCookies() {
            runOnUiThread(() ->
                    CookieManager.getInstance().removeAllCookies(null));
        }

        /** Rotate to landscape for fullscreen viewing, or restore. */
        @JavascriptInterface
        public void setLandscape(boolean landscape) {
            runOnUiThread(() -> {
                setRequestedOrientation(landscape
                        ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                applyImmersive(landscape);
            });
        }

        @JavascriptInterface
        public void vibrate(int ms) {
            runOnUiThread(() -> {
                try {
                    android.os.Vibrator v = (android.os.Vibrator)
                            getSystemService(VIBRATOR_SERVICE);
                    if (v != null) {
                        v.vibrate(android.os.VibrationEffect
                                .createOneShot(ms,
                                        android.os.VibrationEffect
                                                .DEFAULT_AMPLITUDE));
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void setKeepScreenOn(boolean on) {
            runOnUiThread(() -> {
                if (on) {
                    getWindow().addFlags(
                            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    getWindow().clearFlags(
                            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }
    }

    private void applyImmersive(boolean immersive) {
        WindowInsetsController controller =
                getWindow().getInsetsController();
        if (controller == null) return;
        if (immersive) {
            controller.hide(WindowInsets.Type.statusBars()
                    | WindowInsets.Type.navigationBars());
            controller.setSystemBarsBehavior(WindowInsetsController
                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        } else {
            controller.show(WindowInsets.Type.statusBars()
                    | WindowInsets.Type.navigationBars());
        }
    }

    private void showLogin() {
        if (loginOverlay != null) return;
        loginOverlay = new LinearLayout(this);
        loginOverlay.setOrientation(LinearLayout.VERTICAL);
        loginOverlay.setBackgroundColor(Color.WHITE);

        Button close = new Button(this);
        close.setText("关闭登录");
        close.setOnClickListener(v -> hideLogin());
        loginOverlay.addView(close, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        loginWebView = new WebView(this);
        WebSettings ls = loginWebView.getSettings();
        ls.setJavaScriptEnabled(true);
        ls.setDomStorageEnabled(true);
        ls.setLoadWithOverviewMode(true);
        ls.setUseWideViewPort(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(
                loginWebView, true);
        loginWebView.setWebViewClient(new WebViewClient());
        loginWebView.setWebChromeClient(new WebChromeClient());
        loginOverlay.addView(loginWebView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(loginOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        loginWebView.loadUrl("https://passport.bilibili.com/login");

        // Watch for the session cookie; Bilibili sets it on login success.
        cookiePoll = new Runnable() {
            @Override
            public void run() {
                if (loginOverlay == null) return;
                String cookies = CookieManager.getInstance()
                        .getCookie("https://www.bilibili.com");
                if (cookies != null && cookies.contains("SESSDATA=")
                        && cookies.contains("bili_jct=")) {
                    api.setCookiesFromString(cookies);
                    hideLogin();
                    Toast.makeText(MainActivity.this, "登录成功",
                            Toast.LENGTH_SHORT).show();
                    webView.reload();
                    return;
                }
                handler.postDelayed(this, 1000);
            }
        };
        handler.postDelayed(cookiePoll, 1000);
    }

    private void hideLogin() {
        if (cookiePoll != null) handler.removeCallbacks(cookiePoll);
        if (loginOverlay != null) {
            root.removeView(loginOverlay);
            loginOverlay = null;
        }
        if (loginWebView != null) {
            loginWebView.destroy();
            loginWebView = null;
        }
    }

    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view,
                                                WebResourceRequest request) {
            Uri uri = request.getUrl();
            String host = uri.getHost();
            if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                return false;
            }
            // External links (e.g. open in Bilibili) go to the browser/app.
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (Exception ignored) {}
            return true;
        }
    }

    private class Chrome extends WebChromeClient {
        @Override
        public void onShowCustomView(View view, CustomViewCallback callback) {
            if (customView != null) {
                callback.onCustomViewHidden();
                return;
            }
            customView = view;
            customCallback = callback;
            FrameLayout decor = (FrameLayout) getWindow().getDecorView();
            decor.addView(customView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            webView.setVisibility(View.GONE);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            setRequestedOrientation(
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            applyImmersive(true);
        }

        @Override
        public void onHideCustomView() {
            if (customView == null) return;
            FrameLayout decor = (FrameLayout) getWindow().getDecorView();
            decor.removeView(customView);
            customView = null;
            webView.setVisibility(View.VISIBLE);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            setRequestedOrientation(
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            applyImmersive(false);
            if (customCallback != null) {
                customCallback.onCustomViewHidden();
                customCallback = null;
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (loginOverlay != null) {
            hideLogin();
        } else if (customView != null) {
            webView.getWebChromeClient().onHideCustomView();
        } else {
            // Let the page consume back first (exit fake fullscreen,
            // close sheet/modal); otherwise navigate back.
            webView.evaluateJavascript(
                    "window.__onNativeBack ? window.__onNativeBack() : false",
                    value -> {
                        if (!"true".equals(value)) {
                            if (webView.canGoBack()) {
                                webView.goBack();
                            } else {
                                MainActivity.super.onBackPressed();
                            }
                        }
                    });
        }
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        if (webView != null) webView.destroy();
        super.onDestroy();
    }
}
