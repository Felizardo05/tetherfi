package com.androidharness.tetherfi.proxy;

import com.androidharness.tetherfi.core.Policy;
import com.androidharness.tetherfi.core.Store;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * HTTP proxy: plain HTTP forwarding + HTTPS CONNECT raw TCP tunnel
 * (no MITM / no CA substitution - client TLS goes end-to-end inside the tunnel).
 * Outbound sockets use this device's default network (Wi-Fi/mobile).
 */
public final class HttpProxyServer {

    public interface Listener { void onChanged(); }

    private final Policy policy;
    private final Store store;
    private final Listener listener;
    private final Map<String, Long> sessionBytes = new ConcurrentHashMap<String, Long>();

    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean running = false;
    private ExecutorService pool;
    public volatile int port = -1;

    public HttpProxyServer(Policy policy, Store store, Listener listener) {
        this.policy = policy; this.store = store; this.listener = listener;
    }

    /** Bind preferred port, falling forward on BindException (max 20 tries). */
    public synchronized boolean start(int preferredPort) {
        if (running) return true;
        for (int p = preferredPort; p < preferredPort + 20 && p <= 65535; p++) {
            try {
                server = new ServerSocket(p, 50, InetAddress.getByAddress(new byte[]{0,0,0,0}));
                port = p;
                break;
            } catch (IOException e) { server = null; }
        }
        if (server == null) { policy.addLog("HTTP proxy: no free port near " + preferredPort); return false; }
        running = true;
        pool = Executors.newFixedThreadPool(16);
        acceptThread = new Thread(new Runnable() {
            public void run() { acceptLoop(); }
        }, "http-proxy-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        policy.addLog("HTTP proxy listening on " + port);
        notifyChanged();
        return true;
    }

    public synchronized void stop() {
        running = false;
        if (server != null) try { server.close(); } catch (IOException ignored) {}
        server = null;
        if (pool != null) { pool.shutdownNow(); pool = null; }
        if (acceptThread != null) acceptThread.interrupt();
        port = -1;
        notifyChanged();
    }

    public boolean isRunning() { return running; }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket client = server.accept();
                pool.execute(new Runnable() { public void run() { handle(client); } });
            } catch (IOException e) {
                if (running) policy.addLog("HTTP accept error: " + e.getMessage());
                break;
            }
        }
    }

    private void handle(Socket client) {
        String ip = client.getInetAddress() == null ? "" : client.getInetAddress().getHostAddress();
        String mac = MacResolver.macForIp(ip);
        Policy.Client c = policy.getOrCreate(ip, mac);
        try {
            client.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = new BufferedOutputStream(client.getOutputStream());
            String head = readHead(in);
            if (head == null) return;
            String first = head.split("\r\n", 2)[0];
            String[] parts = first.split(" ");
            if (parts.length < 2) { write(out, "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n"); return; }
            String method = parts[0].toUpperCase();
            String target = parts[1];

            String host; int targetPort;
            if ("CONNECT".equals(method)) {
                int i = target.lastIndexOf(':');
                host = i > 0 ? target.substring(0, i) : target;
                targetPort = i > 0 ? parsePort(target.substring(i + 1), 443) : 443;
            } else {
                host = headerValue(head, "Host");
                targetPort = 80;
                // Absolute-form URI: http://host[:port]/...
                if (target.startsWith("http://")) {
                    String rest = target.substring(7);
                    int slash = rest.indexOf('/');
                    String hp = slash >= 0 ? rest.substring(0, slash) : rest;
                    int i = hp.lastIndexOf(':');
                    if (i > 0) { host = hp.substring(0, i); targetPort = parsePort(hp.substring(i + 1), 80); }
                    else host = hp;
                }
                if (host == null || host.isEmpty()) { write(out, "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n"); return; }
                int i = host.lastIndexOf(':');
                if (host.indexOf(':') >= 0 && i > 0 && isNumeric(host.substring(i + 1))) {
                    targetPort = parsePort(host.substring(i + 1), 80); host = host.substring(0, i);
                }
            }

            Policy.Result r = policy.evaluate(ip, mac, host);
            if (r != Policy.Result.APPROVED) {
                write(out, "HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: "
                    + ("TetherFi: " + r.name() + "\r\n").length() + "\r\n\r\nTetherFi: " + r.name() + "\r\n");
                store.save(policy); notifyChanged();
                return;
            }

            Socket upstream = new Socket();
            upstream.connect(new InetSocketAddress(host, targetPort), 10000);
            upstream.setSoTimeout(0);
            long[] counter = new long[2];

            if ("CONNECT".equals(method)) {
                write(out, "HTTP/1.1 200 Connection Established\r\nProxy-agent: TetherFi\r\n\r\n");
                tunnel(client, upstream, in, out, c, counter);
            } else {
                OutputStream uout = new BufferedOutputStream(upstream.getOutputStream());
                uout.write(head.getBytes(StandardCharsets.ISO_8859_1));
                // Forward request body if Content-Length present.
                long len = parseLong(headerValue(head, "Content-Length"), 0);
                byte[] buf = new byte[8192];
                while (len > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, len));
                    if (n < 0) break;
                    uout.write(buf, 0, n); len -= n; counter[0] += n;
                }
                uout.flush();
                pipe(upstream.getInputStream(), out, c, counter, 1);
            }
            try { upstream.close(); } catch (IOException ignored) {}
        } catch (Exception e) {
            policy.addLog("HTTP session error " + ip + ": " + e.getMessage());
        } finally {
            try { client.close(); } catch (IOException ignored) {}
            store.save(policy); notifyChanged();
        }
    }

    private void tunnel(Socket a, Socket b, InputStream ain, OutputStream aout,
                          final Policy.Client c, final long[] counter) throws IOException {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try { pipe(b.getInputStream(), aout, c, counter, 1); } catch (IOException ignored) {}
                try { b.close(); } catch (IOException ignored) {}
            }
        });
        t.setDaemon(true); t.start();
        pipe(ain, b.getOutputStream(), c, counter, 0);
        try { a.close(); } catch (IOException ignored) {}
        try { t.join(2000); } catch (InterruptedException ignored) {}
    }

    /** Copy stream with byte counting + simple per-client throttle pacing. */
    private void pipe(InputStream in, OutputStream out, Policy.Client c, long[] counter, int dir) throws IOException {
        byte[] buf = new byte[8192];
        long windowStart = System.currentTimeMillis();
        long windowBytes = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n == 0) continue;
            throttle(c, windowStart, windowBytes, dir);
            // Recompute window after possible sleep (kept simple, best-effort pacing).
            long now = System.currentTimeMillis();
            if (now - windowStart >= 1000) { windowStart = now; windowBytes = 0; }
            windowBytes += n;
            out.write(buf, 0, n);
            out.flush();
            counter[dir] += n;
            policy.recordBytes(c, n);
        }
    }

    private void throttle(Policy.Client c, long windowStart, long windowBytes, int dir) {
        if (c.throttleKbps <= 0) return;
        long budget = c.throttleKbps * 1024L; // bytes per second
        if (windowBytes >= budget) {
            long elapsed = System.currentTimeMillis() - windowStart;
            long sleep = 1000 - elapsed;
            if (sleep > 0) try { Thread.sleep(sleep); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int b; int matched = 0;
        int[] end = {'\r','\n','\r','\n'};
        while ((b = in.read()) >= 0) {
            bos.write(b);
            if (b == end[matched]) { matched++; if (matched == 4) break; }
            else matched = (b == '\r') ? 1 : 0;
            if (bos.size() > 65536) break;
        }
        return bos.size() == 0 ? null : new String(bos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static String headerValue(String head, String name) {
        for (String line : head.split("\r\n")) {
            int i = line.indexOf(':');
            if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase(name)) return line.substring(i + 1).trim();
        }
        return null;
    }

    private static void write(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.ISO_8859_1)); out.flush();
    }
    private static int parsePort(String s, int def) { try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; } }
    private static long parseLong(String s, long def) { try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; } }
    private static boolean isNumeric(String s) { if (s.isEmpty()) return false; for (int i=0;i<s.length();i++) if(!Character.isDigit(s.charAt(i))) return false; return true; }

    private void notifyChanged() { if (listener != null) listener.onChanged(); }
}
