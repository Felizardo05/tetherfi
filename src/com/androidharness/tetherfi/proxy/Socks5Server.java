package com.androidharness.tetherfi.proxy;

import com.androidharness.tetherfi.core.Policy;
import com.androidharness.tetherfi.core.Store;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Minimal SOCKS5 (no-auth, CONNECT only). Full TCP proxying for clients that
 *  cannot use an HTTP proxy. Binary framing per RFC 1928. */
public final class Socks5Server {

    public interface Listener { void onChanged(); }

    private final Policy policy;
    private final Store store;
    private final Listener listener;
    private ServerSocket server;
    private Thread thread;
    private ExecutorService pool;
    private volatile boolean running = false;
    public volatile int port = -1;

    public Socks5Server(Policy policy, Store store, Listener listener) {
        this.policy = policy; this.store = store; this.listener = listener;
    }

    public synchronized boolean start(int preferredPort) {
        if (running) return true;
        for (int p = preferredPort; p < preferredPort + 20 && p <= 65535; p++) {
            try {
                server = new ServerSocket(p, 50, InetAddress.getByAddress(new byte[]{0,0,0,0}));
                port = p; break;
            } catch (IOException e) { server = null; }
        }
        if (server == null) { policy.addLog("SOCKS5: no free port near " + preferredPort); return false; }
        running = true;
        pool = Executors.newFixedThreadPool(16);
        thread = new Thread(new Runnable() { public void run() { loop(); } }, "socks5-accept");
        thread.setDaemon(true); thread.start();
        policy.addLog("SOCKS5 listening on " + port);
        if (listener != null) listener.onChanged();
        return true;
    }

    public synchronized void stop() {
        running = false;
        if (server != null) try { server.close(); } catch (IOException ignored) {}
        server = null;
        if (pool != null) { pool.shutdownNow(); pool = null; }
        port = -1;
        if (listener != null) listener.onChanged();
    }

    public boolean isRunning() { return running; }

    private void loop() {
        while (running) {
            try {
                final Socket c = server.accept();
                pool.execute(new Runnable() { public void run() { handle(c); } });
            } catch (IOException e) { break; }
        }
    }

    private void handle(Socket client) {
        String ip = client.getInetAddress() == null ? "" : client.getInetAddress().getHostAddress();
        String mac = MacResolver.macForIp(ip);
        Policy.Client pc = policy.getOrCreate(ip, mac);
        Socket upstream = null;
        try {
            client.setSoTimeout(30000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();

            int ver = in.read(); int nmethods = in.read();
            if (ver != 5 || nmethods < 0) return;
            for (int i = 0; i < nmethods; i++) in.read();
            out.write(new byte[]{5, 0}); out.flush(); // no-auth

            int[] req = new int[4];
            for (int i = 0; i < 4; i++) { req[i] = in.read(); if (req[i] < 0) return; }
            if (req[0] != 5 || req[1] != 1) { out.write(new byte[]{5, 7, 0, 1, 0,0,0,0,0,0}); out.flush(); return; } // command not supported

            String host; int port;
            if (req[3] == 3) { // domain
                int len = in.read(); if (len < 0) return;
                byte[] d = new byte[len]; readFully(in, d);
                host = new String(d, "UTF-8");
            } else if (req[3] == 1) { // IPv4
                byte[] a = new byte[4]; readFully(in, a);
                host = InetAddress.getByAddress(a).getHostAddress();
            } else { out.write(new byte[]{5, 8, 0, 1, 0,0,0,0,0,0}); out.flush(); return; }
            port = (in.read() << 8) | in.read();
            if (port < 0) return;

            Policy.Result r = policy.evaluate(ip, mac, host);
            if (r != Policy.Result.APPROVED) {
                out.write(new byte[]{5, 2, 0, 1, 0,0,0,0,0,0}); out.flush(); // connection not allowed
                store.save(policy); return;
            }

            upstream = new Socket();
            upstream.connect(new InetSocketAddress(host, port), 10000);
            out.write(new byte[]{5, 0, 0, 1, 0,0,0,0,0,0}); out.flush();
            final Socket up = upstream;
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try { pipe(up.getInputStream(), client.getOutputStream(), pc); } catch (IOException ignored) {}
                    try { up.close(); } catch (IOException ignored) {}
                }
            });
            t.setDaemon(true); t.start();
            pipe(in, upstream.getOutputStream(), pc);
            try { t.join(1000); } catch (InterruptedException ignored) {}
        } catch (Exception e) {
            policy.addLog("SOCKS5 error " + ip + ": " + e.getMessage());
        } finally {
            try { client.close(); } catch (IOException ignored) {}
            if (upstream != null) try { upstream.close(); } catch (IOException ignored) {}
            store.save(policy);
            if (listener != null) listener.onChanged();
        }
    }

    private void pipe(InputStream in, OutputStream out, Policy.Client c) throws IOException {
        byte[] buf = new byte[8192];
        long start = System.currentTimeMillis(); long win = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (c.throttleKbps > 0 && win >= c.throttleKbps * 1024L) {
                long sleep = 1000 - (System.currentTimeMillis() - start);
                if (sleep > 0) try { Thread.sleep(sleep); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                start = System.currentTimeMillis(); win = 0;
            }
            out.write(buf, 0, n); out.flush();
            win += n; policy.recordBytes(c, n);
        }
    }

    private static void readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) { int n = in.read(b, off, b.length - off); if (n < 0) throw new IOException("eof"); off += n; }
    }
}
