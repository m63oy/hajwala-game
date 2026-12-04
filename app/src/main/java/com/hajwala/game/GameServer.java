package com.hajwala.game;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Tiny WebSocket game server (port 8088). Same protocol as before, rewritten to remove lag:
 *  - every player has its own writer thread + queue, so one slow phone can never stall the others
 *  - position packets are dropped (not queued) when a phone falls behind, so there is no growing delay
 *  - TCP_NODELAY on every socket
 */
public class GameServer {
    static final int PORT = 8088, MAX = 4, LAPS = 3, QUEUE_LIMIT = 40;
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private static class P {
        int id, slot, laps, color = 0xb3121b;
        String name = "Driver", ip = "";
        boolean admin, joined, loop;
        Socket sock;
        final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<byte[]>();
        volatile boolean closing, alive = true;
    }

    private ServerSocket ss;
    private volatile boolean running;
    private final Object lock = new Object();
    private final List<P> players = new ArrayList<P>();
    private final Set<String> banned = new HashSet<String>();
    private String state = "lobby", winner = null;
    private int track = -1, nextId = 1;
    private Timer timer;
    private TimerTask cdTask;

    public void start() {
        if (running) return;
        running = true;
        timer = new Timer("hj-timer", true);
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(PORT));
                    while (running) {
                        final Socket s = ss.accept();
                        Thread h = new Thread(new Runnable() { public void run() { handle(s); } }, "hj-client");
                        h.setDaemon(true);
                        h.start();
                    }
                } catch (IOException e) { /* stopped or port busy */ }
            }
        }, "hj-accept");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try { if (ss != null) ss.close(); } catch (IOException e) { }
        synchronized (lock) {
            for (P p : players) { p.closing = true; p.alive = false; try { p.sock.close(); } catch (IOException e) { } }
            players.clear();
            state = "lobby"; winner = null; track = -1;
            if (cdTask != null) cdTask.cancel();
        }
        if (timer != null) { timer.cancel(); timer = null; }
    }

    /* ---------------- connection handling ---------------- */
    private void handle(final Socket s) {
        final P p = new P();
        p.sock = s;
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            s.setSoTimeout(20000);
            InetAddress ia = s.getInetAddress();
            p.ip = ia == null ? "" : ia.getHostAddress();
            p.loop = ia != null && ia.isLoopbackAddress();
            InputStream in = new BufferedInputStream(s.getInputStream(), 4096);
            OutputStream out = s.getOutputStream();

            String key = null, line;
            int n = 0;
            while ((line = readLine(in)) != null && line.length() > 0) {
                if (++n > 64) throw new IOException("too many headers");
                if (line.toLowerCase().startsWith("sec-websocket-key:")) key = line.substring(18).trim();
            }
            if (key == null) { s.close(); return; }
            String acc = Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes("UTF-8")), Base64.NO_WRAP);
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + acc + "\r\n\r\n").getBytes("UTF-8"));
            out.flush();
            startWriter(p, out);

            DataInputStream d = new DataInputStream(in);
            while (running && p.alive) {
                int b0 = d.readUnsignedByte(), b1 = d.readUnsignedByte();
                int op = b0 & 15;
                boolean masked = (b1 & 128) != 0;
                long len = b1 & 127;
                if (len == 126) len = d.readUnsignedShort(); else if (len == 127) len = d.readLong();
                if (len < 0 || len > 65536) break;
                byte[] mk = new byte[4];
                if (masked) d.readFully(mk);
                byte[] pl = new byte[(int) len];
                d.readFully(pl);
                if (masked) for (int i = 0; i < pl.length; i++) pl[i] ^= mk[i & 3];
                if (op == 8) break;
                if (op == 9) p.q.offer(frame(10, pl));
                else if (op == 1 || op == 0) onMsg(p, new String(pl, "UTF-8"));
            }
        } catch (Exception e) {
            /* connection lost */
        } finally {
            drop(p);
        }
    }

    private void startWriter(final P p, final OutputStream out) {
        Thread w = new Thread(new Runnable() {
            public void run() {
                try {
                    while (true) {
                        byte[] f = p.q.poll(250, TimeUnit.MILLISECONDS);
                        if (f == null) { if (p.closing || !running) break; continue; }
                        out.write(f);
                        if (p.q.isEmpty()) out.flush();
                    }
                } catch (Exception e) {
                    /* ignore */
                } finally {
                    p.alive = false;
                    try { p.sock.close(); } catch (IOException e) { }
                }
            }
        }, "hj-writer");
        w.setDaemon(true);
        w.start();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) throw new IOException("header too long");
        }
        if (c == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    static byte[] frame(int op, byte[] pl) {
        int n = pl.length, hl = n < 126 ? 2 : (n < 65536 ? 4 : 10);
        byte[] f = new byte[hl + n];
        f[0] = (byte) (0x80 | op);
        if (n < 126) f[1] = (byte) n;
        else if (n < 65536) { f[1] = 126; f[2] = (byte) (n >> 8); f[3] = (byte) n; }
        else { f[1] = 127; for (int i = 0; i < 8; i++) f[2 + i] = (byte) (((long) n) >> (56 - 8 * i)); }
        System.arraycopy(pl, 0, f, hl, n);
        return f;
    }

    private static byte[] text(String s) {
        try { return frame(1, s.getBytes("UTF-8")); } catch (Exception e) { return frame(1, new byte[0]); }
    }

    private void sendTo(P p, String json) { p.q.offer(text(json)); }

    /* ---------------- game logic ---------------- */
    private void onMsg(P p, String txt) {
        try {
            JSONObject o = new JSONObject(txt);
            String t = o.optString("t");

            if (t.equals("s")) {                       // position update: relay to everyone else immediately
                if (!p.joined) return;
                o.put("id", p.id);
                byte[] f = text(o.toString());
                synchronized (lock) {
                    for (P q : players) if (q != p && q.joined && q.q.size() < QUEUE_LIMIT) q.q.offer(f);
                }
                return;
            }

            synchronized (lock) {
                if (t.equals("join")) {
                    if (p.joined) return;
                    if (banned.contains(p.ip)) { sendTo(p, "{\"t\":\"banned\"}"); p.closing = true; return; }
                    if (players.size() >= MAX) { sendTo(p, "{\"t\":\"full\"}"); p.closing = true; return; }
                    String name = o.optString("name", "Driver").replaceAll("[<>&\"'`\\\\]", "").trim();
                    if (name.length() == 0) name = "Driver";
                    if (name.length() > 12) name = name.substring(0, 12);
                    p.name = name;
                    p.color = o.optInt("color", 0xb3121b);
                    p.id = nextId++;
                    p.slot = freeSlot();
                    p.laps = 0;
                    p.joined = true;
                    boolean hasAdmin = false;
                    for (P q : players) if (q.admin) hasAdmin = true;
                    p.admin = p.loop || !hasAdmin;
                    players.add(p);
                    sendTo(p, "{\"t\":\"welcome\",\"id\":" + p.id + ",\"admin\":" + p.admin + "}");
                    broadcastPlayers();
                    return;
                }
                if (!p.joined) return;

                if (t.equals("lap")) {
                    if (!state.equals("race")) return;
                    int n = o.optInt("n");
                    if (n > p.laps) {
                        p.laps = n;
                        if (n >= LAPS && winner == null) { winner = p.name; state = "done"; }
                        broadcastPlayers();
                    }
                } else if (t.equals("start")) {
                    if (!p.admin || state.equals("count")) return;
                    state = "count"; winner = null;
                    for (P q : players) q.laps = 0;
                    broadcastPlayers();
                    if (cdTask != null) cdTask.cancel();
                    cdTask = new TimerTask() {
                        public void run() {
                            synchronized (lock) {
                                if (state.equals("count")) { state = "race"; broadcastPlayers(); }
                            }
                        }
                    };
                    if (timer != null) timer.schedule(cdTask, 3200);
                } else if (t.equals("reset")) {
                    if (!p.admin) return;
                    if (cdTask != null) cdTask.cancel();
                    state = "lobby"; winner = null;
                    for (P q : players) q.laps = 0;
                    broadcastPlayers();
                } else if (t.equals("track")) {
                    if (!p.admin) return;
                    int n = o.optInt("n", 0);
                    if (n < 0 || n > 9) return;
                    if (state.equals("count") || state.equals("race")) return;
                    track = n;
                    if (state.equals("done")) { state = "lobby"; winner = null; for (P q : players) q.laps = 0; }
                    broadcastPlayers();
                } else if (t.equals("kick") || t.equals("ban")) {
                    if (!p.admin) return;
                    int id = o.optInt("id");
                    for (P q : players) {
                        if (q.id == id && q != p) {
                            if (t.equals("ban")) { banned.add(q.ip); sendTo(q, "{\"t\":\"banned\"}"); }
                            else sendTo(q, "{\"t\":\"kick\"}");
                            q.closing = true;
                        }
                    }
                }
            }
        } catch (Exception e) {
            /* bad packet: ignore */
        }
    }

    private int freeSlot() {
        for (int s = 0; s < MAX; s++) {
            boolean used = false;
            for (P q : players) if (q.slot == s) used = true;
            if (!used) return s;
        }
        return 0;
    }

    private void drop(P p) {
        p.alive = false;
        p.closing = true;
        synchronized (lock) {
            if (players.remove(p)) {
                if (p.admin) {
                    p.admin = false;
                    if (!players.isEmpty()) players.get(0).admin = true;
                }
                if (players.isEmpty()) {
                    state = "lobby"; winner = null; track = -1;
                    if (cdTask != null) cdTask.cancel();
                } else {
                    broadcastPlayers();
                }
            }
        }
        try { p.sock.close(); } catch (IOException e) { }
    }

    private void broadcastPlayers() {          // call with lock held
        byte[] f = text(playersJson());
        for (P q : players) q.q.offer(f);
    }

    private String playersJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "players");
            o.put("state", state);
            o.put("winner", winner == null ? JSONObject.NULL : winner);
            o.put("track", track);
            JSONArray a = new JSONArray();
            for (P q : players) {
                JSONObject j = new JSONObject();
                j.put("id", q.id);
                j.put("name", q.name);
                j.put("color", q.color);
                j.put("slot", q.slot);
                j.put("laps", q.laps);
                j.put("admin", q.admin);
                a.put(j);
            }
            o.put("list", a);
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }
}
