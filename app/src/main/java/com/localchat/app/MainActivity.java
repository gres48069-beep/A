package com.localchat.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {

    private static final int PORT = 8080;
    private LocalChatServer server;
    private WebView webView;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        String localIp = getLocalIpAddress();
        String shareUrl = "http://" + localIp + ":" + PORT;

        server = new LocalChatServer(PORT, shareUrl);
        server.start();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        TextView banner = new TextView(this);
        banner.setText("رابط الشبكة المحلية: " + shareUrl);
        banner.setTextColor(Color.WHITE);
        banner.setBackgroundColor(Color.parseColor("#0F766E"));
        banner.setPadding(24, 20, 24, 20);
        banner.setTextSize(14);
        banner.setGravity(Gravity.CENTER);
        root.addView(banner);

        webView = new WebView(this);
        LinearLayout.LayoutParams webParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        webView.setLayoutParams(webParams);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        webView.setWebViewClient(new WebViewClient());
        root.addView(webView);

        setContentView(root);
        webView.loadUrl("http://127.0.0.1:" + PORT + "/");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (server != null) {
            server.stopServer();
        }
    }

    private String getLocalIpAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                Enumeration<InetAddress> addresses = iface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    private static class ChatMessage {
        final int id;
        final String sender;
        final String text;
        final String time;

        ChatMessage(int id, String sender, String text, String time) {
            this.id = id;
            this.sender = sender;
            this.text = text;
            this.time = time;
        }

        JSONObject toJson() throws Exception {
            JSONObject obj = new JSONObject();
            obj.put("id", id);
            obj.put("sender", sender);
            obj.put("text", text);
            obj.put("time", time);
            return obj;
        }
    }

    private class LocalChatServer {
        private final int port;
        private final String shareUrl;
        private final List<ChatMessage> messages = new CopyOnWriteArrayList<>();
        private final AtomicInteger nextId = new AtomicInteger(1);
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private ServerSocket serverSocket;
        private volatile boolean running = false;

        LocalChatServer(int port, String shareUrl) {
            this.port = port;
            this.shareUrl = shareUrl;
        }

        void start() {
            running = true;
            pool.execute(() -> {
                try {
                    serverSocket = new ServerSocket(port);
                    while (running) {
                        Socket client = serverSocket.accept();
                        pool.execute(() -> handleClient(client));
                    }
                } catch (IOException ignored) {
                }
            });
        }

        void stopServer() {
            running = false;
            try {
                if (serverSocket != null) serverSocket.close();
            } catch (IOException ignored) {
            }
            pool.shutdownNow();
        }

        private void handleClient(Socket socket) {
            try (Socket s = socket;
                 InputStream in = new BufferedInputStream(s.getInputStream());
                 OutputStream out = s.getOutputStream()) {

                String requestLine = readLine(in);
                if (requestLine == null || requestLine.isEmpty()) return;

                String[] parts = requestLine.split(" ");
                if (parts.length < 2) return;
                String method = parts[0];
                String path = parts[1];

                int contentLength = 0;
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    String lower = line.toLowerCase(Locale.US);
                    if (lower.startsWith("content-length:")) {
                        try {
                            contentLength = Integer.parseInt(line.substring(15).trim());
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }

                if ("OPTIONS".equalsIgnoreCase(method)) {
                    writeResponse(out, "204 No Content", "text/plain", new byte[0]);
                    return;
                }

                if ("GET".equalsIgnoreCase(method) && "/".equals(path)) {
                    byte[] html = loadAsset("index.html");
                    writeResponse(out, "200 OK", "text/html; charset=UTF-8", html);
                } else if ("GET".equalsIgnoreCase(method) && "/api/info".equals(path)) {
                    JSONObject info = new JSONObject();
                    info.put("url", shareUrl);
                    writeResponse(out, "200 OK", "application/json; charset=UTF-8",
                            info.toString().getBytes(StandardCharsets.UTF_8));
                } else if ("GET".equalsIgnoreCase(method) && path.startsWith("/api/messages")) {
                    int since = 0;
                    int idx = path.indexOf("since=");
                    if (idx != -1) {
                        try {
                            since = Integer.parseInt(path.substring(idx + 6).replaceAll("[^0-9]", ""));
                        } catch (Exception ignored) {
                        }
                    }
                    JSONArray arr = new JSONArray();
                    for (ChatMessage msg : messages) {
                        if (msg.id > since) {
                            arr.put(msg.toJson());
                        }
                    }
                    writeResponse(out, "200 OK", "application/json; charset=UTF-8",
                            arr.toString().getBytes(StandardCharsets.UTF_8));
                } else if ("POST".equalsIgnoreCase(method) && "/api/messages".equals(path)) {
                    byte[] body = readExactBytes(in, contentLength);
                    JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    String sender = req.optString("sender", "مستخدم").trim();
                    String text = req.optString("text", "").trim();
                    if (sender.isEmpty()) sender = "مستخدم";
                    if (!text.isEmpty()) {
                        String time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date());
                        ChatMessage msg = new ChatMessage(nextId.getAndIncrement(), sender, text, time);
                        messages.add(msg);
                        if (messages.size() > 200) {
                            messages.remove(0);
                        }
                        writeResponse(out, "200 OK", "application/json; charset=UTF-8",
                                msg.toJson().toString().getBytes(StandardCharsets.UTF_8));
                    } else {
                        writeResponse(out, "400 Bad Request", "application/json; charset=UTF-8",
                                "{"error":"empty"}".getBytes(StandardCharsets.UTF_8));
                    }
                } else {
                    writeResponse(out, "404 Not Found", "text/plain",
                            "Not Found".getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {
            }
        }

        private byte[] loadAsset(String name) throws IOException {
            try (InputStream is = getAssets().open(name);
                 ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
                byte[] data = new byte[4096];
                int n;
                while ((n = is.read(data)) != -1) {
                    buffer.write(data, 0, n);
                }
                return buffer.toByteArray();
            }
        }

        private String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') break;
                if (b != '\r') baos.write(b);
            }
            if (b == -1 && baos.size() == 0) return null;
            return baos.toString("UTF-8");
        }

        private byte[] readExactBytes(InputStream in, int length) throws IOException {
            if (length <= 0) return new byte[0];
            byte[] buf = new byte[length];
            int read = 0;
            while (read < length) {
                int r = in.read(buf, read, length - read);
                if (r == -1) break;
                read += r;
            }
            return buf;
        }

        private void writeResponse(OutputStream out, String status, String contentType, byte[] body) throws IOException {
            String headers = "HTTP/1.1 " + status + "\r\n"
                    + "Content-Type: " + contentType + "\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                    + "Access-Control-Allow-Headers: Content-Type\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
        }
    }
}
