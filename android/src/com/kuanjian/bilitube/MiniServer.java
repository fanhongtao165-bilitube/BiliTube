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
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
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
    private static final int MAX_BODY = 10 * 1024 * 1024;
    private static final Set<String> WRITE_ROUTES = new HashSet<>(
            Arrays.asList("action", "postcomment", "postdanmaku",
                    "dmsend", "logout", "uploadimg"));

    private final Context ctx;
    private final BiliApi api;
    private final String token;
    private ServerSocket socket;
    private ExecutorService pool;

    public MiniServer(Context ctx, BiliApi api) {
        this.ctx = ctx;
        this.api = api;
        // Random per-startup token injected into index.html; write
        // routes require it so another app/page on the device cannot
        // drive local write actions through this server.
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder();
        for (byte b : raw) sb.append(String.format("%02x", b));
        token = sb.toString();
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

    private boolean tokenOk(String given) {
        return given != null && MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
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
            if (first.length < 2) {
                respond(out, 400, "Bad Request", "text/plain",
                        "bad request".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String method = first[0];
            if (!method.equals("GET") && !method.equals("POST")) {
                respond(out, 405, "Method Not Allowed", "text/plain",
                        "method not allowed".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String path = first[1];
            String range = null;
            String reqToken = null;
            long contentLength = 0;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon <= 0) continue;
                String name = lines[i].substring(0, colon).trim();
                String value = lines[i].substring(colon + 1).trim();
                if (name.equalsIgnoreCase("Range")) {
                    range = value;
                } else if (name.equalsIgnoreCase("X-BT-Token")) {
                    reqToken = value;
                } else if (name.equalsIgnoreCase("Content-Length")) {
                    try {
                        contentLength = Long.parseLong(value);
                    } catch (NumberFormatException e) {
                        contentLength = -1;
                    }
                    if (contentLength < 0) {
                        respond(out, 400, "Bad Request", "text/plain",
                                "bad content-length"
                                        .getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (contentLength > MAX_BODY) {
                        respond(out, 413, "Payload Too Large", "text/plain",
                                "body too large"
                                        .getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                }
            }
            String reqBody = null;
            if (contentLength > 0) {
                byte[] buf = new byte[(int) contentLength];
                int got = 0;
                while (got < contentLength) {
                    int n = in.read(buf, got, (int) contentLength - got);
                    if (n < 0) break;
                    got += n;
                }
                reqBody = new String(buf, 0, got, StandardCharsets.UTF_8);
            }

            Uri uri = Uri.parse(path);
            String route = uri.getPath() == null ? "/" : uri.getPath();
            if (route.equals("/") || route.equals("/index.html")) {
                try {
                    String html = new String(
                            readAll(ctx.getAssets().open("index.html")),
                            StandardCharsets.UTF_8);
                    byte[] body = html.replace("__BT_TOKEN_PLACEHOLDER__",
                            token).getBytes(StandardCharsets.UTF_8);
                    respond(out, 200, "OK", "text/html; charset=utf-8", body);
                } catch (Exception e) {
                    respondJsonError(out, e);
                }
            } else if (route.equals("/api/stream")) {
                try {
                    stream(out, uri, range);
                } catch (Exception e) {
                    respondJsonError(out, e);
                }
            } else if (route.equals("/api/proxy")) {
                try {
                    proxy(out, uri, range);
                } catch (Exception e) {
                    respondJsonError(out, e);
                }
            } else if (route.startsWith("/api/")) {
                if (WRITE_ROUTES.contains(route.substring(5))
                        && !tokenOk(reqToken)) {
                    JSONObject err = new JSONObject();
                    err.put("error", "forbidden");
                    respond(out, 403, "Forbidden",
                            "application/json; charset=utf-8",
                            err.toString().getBytes(StandardCharsets.UTF_8));
                    return;
                }
                Map<String, String> q = new HashMap<>();
                for (String name : uri.getQueryParameterNames()) {
                    q.put(name, uri.getQueryParameter(name));
                }
                if (reqBody != null) q.put("__body", reqBody);
                try {
                    JSONObject result = api.api(route.substring(5), q);
                    respond(out, 200, "OK", "application/json; charset=utf-8",
                            result.toString().getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) {
                    respondJsonError(out, e);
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

    private void respondJsonError(OutputStream out, Exception e) {
        try {
            JSONObject err = new JSONObject();
            String msg = e.getMessage();
            err.put("error", msg == null || msg.isEmpty()
                    ? e.getClass().getSimpleName() : msg);
            respond(out, 502, "Bad Gateway",
                    "application/json; charset=utf-8",
                    err.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // Response head may already be on the wire; just close.
        }
    }

    private void proxy(OutputStream out, Uri uri, String range)
            throws Exception {
        String enc = uri.getQueryParameter("u");
        String url = new String(android.util.Base64.decode(enc,
                android.util.Base64.URL_SAFE), StandardCharsets.UTF_8);
        Uri target = Uri.parse(url);
        String scheme = target.getScheme();
        String host = target.getHost();
        boolean allowed = false;
        if (host != null) {
            String h = host.toLowerCase();
            for (String d : new String[]{"bilivideo.com", "bilivideo.cn",
                    "akamaized.net"}) {
                if (h.equals(d) || h.endsWith("." + d)) allowed = true;
            }
        }
        if (!allowed || !("http".equals(scheme) || "https".equals(scheme))) {
            respond(out, 403, "Forbidden", "text/plain",
                    "bad host".getBytes(StandardCharsets.UTF_8));
            return;
        }
        // Never follow redirects server-side: the target was checked
        // against the whitelist, a redirect could leave it. The 3xx
        // status and Location are passed through instead.
        forward(out, url, range, false);
    }

    private void stream(OutputStream out, Uri uri, String range)
            throws Exception {
        String url = api.streamUrl(
                uri.getQueryParameter("bvid"),
                uri.getQueryParameter("cid"),
                uri.getQueryParameter("qn") == null
                        ? "64" : uri.getQueryParameter("qn"),
                uri.getQueryParameter("ep_id"));
        // The stream URL comes from Bilibili's API, not the client,
        // so following its redirects stays server-side as before.
        forward(out, url, range, true);
    }

    private void forward(OutputStream out, String url, String range,
                         boolean followRedirects) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(followRedirects);
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", BiliApi.UA);
        c.setRequestProperty("Referer", "https://www.bilibili.com/");
        if (range != null) c.setRequestProperty("Range", range);
        int code = c.getResponseCode();
        InputStream body = code >= 400 ? c.getErrorStream()
                : c.getInputStream();
        if (body == null) {
            c.disconnect();
            respond(out, 502, "Bad Gateway", "text/plain",
                    "upstream error".getBytes(StandardCharsets.UTF_8));
            return;
        }
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ')
                .append(reason(code)).append("\r\n");
        String type = c.getContentType();
        h.append("Content-Type: ")
                .append(type == null ? "video/mp4" : type).append("\r\n");
        for (String name : new String[]{"Content-Length", "Content-Range",
                "Accept-Ranges", "Location"}) {
            String v = c.getHeaderField(name);
            if (v != null) h.append(name).append(": ").append(v).append("\r\n");
        }
        h.append("Connection: close\r\n\r\n");
        try {
            out.write(h.toString().getBytes(StandardCharsets.UTF_8));
            byte[] buf = new byte[65536];
            int n;
            while ((n = body.read(buf)) != -1) out.write(buf, 0, n);
        } finally {
            try { body.close(); } catch (IOException ignored) {}
            c.disconnect();
        }
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 301: return "Moved Permanently";
            case 302: return "Found";
            case 303: return "See Other";
            case 307: return "Temporary Redirect";
            case 308: return "Permanent Redirect";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 416: return "Range Not Satisfiable";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return code < 400 ? "OK" : "Error";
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
