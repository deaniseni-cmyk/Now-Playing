package com.nowplaying.glass;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

/**
 * Party mode: a tiny local HTTP server so friends on the same Wi-Fi can
 * open a page showing the synced lyric line big on their own phones.
 * No QR library is bundled, so the settings sheet shows the URL as text.
 */
final class PartyServer {
    static final int PORT = 8765;

    private static ServerSocket socket;
    private static Thread thread;
    private static volatile boolean running = false;

    private static volatile String title = "";
    private static volatile String artist = "";
    private static volatile String line = "";
    private static volatile String next = "";
    private static volatile boolean playing = false;

    private PartyServer() {
    }

    static synchronized boolean start() {
        if (running) return true;
        try {
            socket = new ServerSocket(PORT);
        } catch (Exception e) {
            return false;
        }
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    Socket client = null;
                    try {
                        client = socket.accept();
                        handle(client);
                    } catch (Exception ignored) {
                    } finally {
                        try {
                            if (client != null) client.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }, "party-server");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    static synchronized void stop() {
        running = false;
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
        thread = null;
    }

    static void update(String t, String a, String l, String n, boolean p) {
        title = t == null ? "" : t;
        artist = a == null ? "" : a;
        line = l == null ? "" : l;
        next = n == null ? "" : n;
        playing = p;
    }

    /** Local Wi-Fi URL friends should open, or "" if no LAN address. */
    static String url() {
        try {
            for (NetworkInterface ni
                    : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress addr
                        : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return "http://" + addr.getHostAddress() + ":" + PORT;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static void handle(Socket client) throws Exception {
        client.setSoTimeout(4000);
        BufferedReader in = new BufferedReader(
                new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
        String request = in.readLine();
        if (request == null) return;
        String path = "/";
        String[] parts = request.split(" ");
        if (parts.length >= 2) path = parts[1];

        String body;
        String type;
        if (path.startsWith("/state")) {
            JSONObject o = new JSONObject();
            o.put("title", title);
            o.put("artist", artist);
            o.put("line", line);
            o.put("next", next);
            o.put("playing", playing);
            body = o.toString();
            type = "application/json; charset=utf-8";
        } else {
            body = PAGE;
            type = "text/html; charset=utf-8";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        OutputStream out = client.getOutputStream();
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + type
                + "\r\nContent-Length: " + bytes.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private static final String PAGE =
            "<!DOCTYPE html><html><head><meta charset=utf-8>"
            + "<meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<title>Now Playing — Party</title><style>"
            + "body{margin:0;min-height:100vh;display:flex;flex-direction:column;"
            + "justify-content:center;align-items:center;text-align:center;padding:24px;"
            + "box-sizing:border-box;background:radial-gradient(60% 60% at 30% 20%,#5a3b68,#0b0b0f 75%);"
            + "color:#fff;font-family:system-ui,sans-serif}"
            + "#song{opacity:.65;font-size:16px;margin-bottom:28px}"
            + "#line{font-size:clamp(30px,8vw,56px);font-weight:800;line-height:1.2}"
            + "#next{opacity:.45;font-size:clamp(18px,4.5vw,28px);font-weight:600;margin-top:26px}"
            + "#mark{position:fixed;bottom:18px;opacity:.5;font-size:13px;font-weight:600}"
            + "</style></head><body>"
            + "<div id=song>Waiting for music…</div><div id=line>♪</div>"
            + "<div id=next></div><div id=mark>Now Playing · Party</div>"
            + "<script>async function tick(){try{const r=await fetch('/state');"
            + "const s=await r.json();"
            + "document.getElementById('song').textContent="
            + "(s.title||'Nothing playing')+(s.artist?' — '+s.artist:'');"
            + "document.getElementById('line').textContent=s.line||'♪';"
            + "document.getElementById('next').textContent=s.next||'';"
            + "}catch(e){}}tick();setInterval(tick,700);</script></body></html>";
}
