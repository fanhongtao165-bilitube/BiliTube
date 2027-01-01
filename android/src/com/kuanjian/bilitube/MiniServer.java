package com.kuanjian.bilitube;

import android.content.Context;
import android.net.Uri;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Tiny HTTP server inside the app, bound to 127.0.0.1.
 * Serves the UI from assets, proxies Bilibili APIs, and forwards the
 * video stream with Range support. A real local server is used instead
 * of WebView request interception because many WebView versions do not
 * reliably route <video> media requests through the interceptor.
 */
public class MiniServer {
    private final Context ctx;
    private final BiliApi api;
    private ServerSocket socket;
    private ExecutorService pool;

    public MiniServer(Context ctx, BiliApi api) {
        this.ctx = ctx;
        this.api = api;
    }

    public int start() throws IOException {
        // Fixed port: localStorage is per-origin, so a random port
        // would wipe saved settings on every launch.
        IOException last = null;
        for (int port : new int[]{18765, 18766, 18767, 18768, 0}) {
            try {
                socket = new ServerSocket(port, 50,
                        InetAddress.getByName("127.0.0.1"));
                last = null;
                break;
            } catch (IOException e) {
                last = e;
            }
        }
        if (socket == null) throw last;
        pool = Executors.newCachedThreadPool();
        Thread t = new Thread(() -> {
            while (!socket.isClosed()) {
                try {
                    Socket client = socket.accept();
                    pool.execute(() -> handle(client));
                } catch (IOException e) {
                    if (socket.isClosed()) return;
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return socket.getLocalPort();
    }

    public void stop() {
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        if (pool != null) pool.shutdownNow();
    }

    private void handle(Socket client) {
        try {
            client.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();

            String head = readHead(in);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String[] first = lines[0].split(" ");
            if (first.length < 2) return;
            String path = first[1];
            String range = null;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0 && lines[i].substring(0, colon)
                        .trim().equalsIgnoreCase("Range")) {
                    range = lines[i].substring(colon + 1).trim();
                }
            }

            Uri uri = Uri.parse(path);
            String route = uri.getPath() == null ? "/" : uri.getPath();
            if (route.equals("/") || route.equals("/index.html")) {
                byte[] body = readAll(ctx.getAssets().open("index.html"));
                respond(out, 200, "OK", "text/html; charset=utf-8", body);
            } else if (route.equals("/api/stream")) {
                stream(out, uri, range);
            } else if (route.equals("/api/proxy")) {
                proxy(out, uri, range);
            } else if (route.startsWith("/api/")) {
                Map<String, String> q = new HashMap<>();
                for (String name : uri.getQueryParameterNames()) {
                    q.put(name, uri.getQueryParameter(name));
                }
                try {
                    JSONObject result = api.api(route.substring(5), q);
                    respond(out, 200, "OK", "application/json; charset=utf-8",
                            result.toString().getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) {
                    JSONObject err = new JSONObject();
                    err.put("error", String.valueOf(e.getMessage()));
                    respond(out, 502, "Bad Gateway",
                            "application/json; charset=utf-8",
                            err.toString().getBytes(StandardCharsets.UTF_8));
                }
            } else {
                respond(out, 404, "Not Found", "text/plain",
                        "not found".getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
        } catch (Exception e) {
            // Often just the client going away mid-request; log for logcat.
            e.printStackTrace();
        } finally {
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private void proxy(OutputStream out, Uri uri, String range)
            throws Exception {
        String enc = uri.getQueryParameter("u");
        String url = new String(android.util.Base64.decode(enc,
                android.util.Base64.URL_SAFE), StandardCharsets.UTF_8);
        String host = Uri.parse(url).getHost();
        if (host == null || !(host.endsWith("bilivideo.com")
                || host.endsWith("bilivideo.cn")
                || host.endsWith("akamaized.net"))) {
            respond(out, 403, "Forbidden", "text/plain",
                    "bad host".getBytes(StandardCharsets.UTF_8));
            return;
        }
        forward(out, url, range);
    }

    private void forward(OutputStream out, String url, String range)
            throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", BiliApi.UA);
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        if (range != null) c.setRequestProperty("Range", range);
        int code = c.getResponseCode();
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ')
                .append(code == 206 ? "Partial Content" : "OK").append("\r\n");
        String type = c.getContentType();
        h.append("Content-Type: ")
                .append(type == null ? "video/mp4" : type).append("\r\n");
        for (String name : new String[]{"Content-Length", "Content-Range",
                "Accept-Ranges"}) {
            String v = c.getHeaderField(name);
            if (v != null) h.append(name).append(": ").append(v).append("\r\n");
        }
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        try (InputStream body = c.getInputStream()) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = body.read(buf)) != -1) out.write(buf, 0, n);
        } finally {
            c.disconnect();
        }
    }

    private void stream(OutputStream out, Uri uri, String range)
            throws Exception {
        String url = api.streamUrl(
                uri.getQueryParameter("bvid"),
                uri.getQueryParameter("cid"),
                uri.getQueryParameter("qn") == null
                        ? "64" : uri.getQueryParameter("qn"),
                uri.getQueryParameter("ep_id"));
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", BiliApi.UA);
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        if (range != null) c.setRequestProperty("Range", range);
        int code = c.getResponseCode();
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ')
                .append(code == 206 ? "Partial Content" : "OK").append("\r\n");
        String type = c.getContentType();
        h.append("Content-Type: ")
                .append(type == null ? "video/mp4" : type).append("\r\n");
        for (String name : new String[]{"Content-Length", "Content-Range",
                "Accept-Ranges"}) {
            String v = c.getHeaderField(name);
            if (v != null) h.append(name).append(": ").append(v).append("\r\n");
        }
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        try (InputStream body = c.getInputStream()) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = body.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } finally {
            c.disconnect();
        }
    }

    private void respond(OutputStream out, int code, String reason,
                         String type, byte[] body) throws IOException {
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
    }

    private String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (buf.size() > 65536) return null;
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') matched++;
            else matched = (b == '\r') ? 1 : 0;
            if (matched == 4) break;
        }
        if (buf.size() == 0) return null;
        return buf.toString("UTF-8");
    }

    private byte[] readAll(InputStream in) throws IOException {
        try (InputStream input = in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = input.read(chunk)) != -1) buf.write(chunk, 0, n);
            return buf.toByteArray();
        }
    }
}
