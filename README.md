# TetherFi

Share this phone's internet with other devices over a Wi-Fi Direct group —
no root, no Shizuku. The phone becomes the group owner (a private hotspot);
clients get `192.168.49.x` addresses and must use this app's proxy, which
enforces a **zero-trust** access policy on every connection.

## How it works

```
Client device ──Wi-Fi Direct──► Phone (group owner, 192.168.49.1)
                                   ├─ HttpProxyServer  :8080  (HTTP + HTTPS CONNECT tunnel)
                                   ├─ Socks5Server     :1080  (SOCKS5 CONNECT)
                                   └─ Policy           (evaluated per connection)
                                          │
                                          └─► upstream: this phone's Wi-Fi / mobile data
```

HTTPS is a raw TCP tunnel inside `CONNECT` — no MITM, no certificate
substitution. Plain HTTP is forwarded to the origin. SOCKS5 is for clients
that cannot set an HTTP proxy.

## Zero-trust policy (strict evaluation order)

Every proxy connection is evaluated, in this order, by
`core/Policy.java`:

1. **BANNED** — device explicitly banned by IP/MAC
2. **KILL_SWITCH** — global kill-switch on, or outside the allowed schedule
3. **UNAPPROVED** — device is new/pending. *Every new device starts blocked.*
4. **DOMAIN_BLOCKED** — target host in the blocklist
5. **QUOTA_EXCEEDED** — daily data quota exhausted
6. **APPROVED** — allowed, subject to per-client throttle

Approving a device persists: it keeps access on reconnect until you
Revoke, Block, or Ban it in the dashboard. Blocked/pending attempts are
logged and shown in the app; HTTP clients get `403 TetherFi: <RESULT>`.

## Client setup

1. On the host phone: open TetherFi → set SSID/password (optional) →
   **Start sharing**. Grant Location / Nearby devices permission.
2. On the client: join the `TetherFi` Wi-Fi Direct network.
3. Point the client at the proxy: host `192.168.49.1`, port `8080` (HTTP)
   or `1080` (SOCKS5). Android per-Wi-Fi proxy settings, most browser/OS
   proxy settings, or `curl -x http://192.168.49.1:8080 https://example.com`.
4. The first connection appears as **PENDING** in the host dashboard.
   Tap **Approve** — then traffic flows. Test: try the proxy *before*
   approving; you should get `403`.

## Limitations (Android platform)

- Wi-Fi Direct group-owner SSID/password/band control needs API 29+
  (`WifiP2pConfig.Builder`); below that the system generates credentials
  and we read them back. Band (2.4/5 GHz) is a hint — firmware may ignore it.
- Android 12+ needs Location; Android 13+ needs Nearby Wi-Fi devices permission.
- Not every app honours system proxy settings. SOCKS5 covers those that
  support it; apps with hardcoded direct connections will not be proxied.
- Client MACs may be randomized/unavailable; identity then falls back to IP
  (`/proc/net/arp` lookup is best-effort in `proxy/MacResolver.java`).
- Daily quota resets at local midnight (lazy, on next evaluate).

## Build

Gradle-less route (`aapt2 + javac + d8 + apksigner`):

```sh
sh build-apk.sh .    # produces build/com.androidharness.tetherfi.apk
```

Note: build in a local (non-emulated-storage) directory — `aapt2` can
bus-error when writing intermediates to `/sdcard`.

## Test (zero-trust logic, host-side)

```sh
javac -d /tmp/pt src/com/androidharness/tetherfi/core/Policy.java test/PolicyTest.java
java -cp /tmp/pt PolicyTest
```

## Project layout

```
AndroidManifest.xml
src/com/androidharness/tetherfi/
  core/    Policy (pure Java, testable) · Store (SharedPreferences+JSON)
  proxy/   HttpProxyServer · Socks5Server · MacResolver
  wifi/    WifiDirectManager (group owner)
  service/ TetherForegroundService (wires wifi + proxies + policy)
  boot/    BootReceiver (opt-in autostart)
  main/    MainActivity (dashboard)
test/      PolicyTest.java
```

`shortcut:` persistence is SharedPreferences+JSON, not Room — the
Gradle-less build has no annotation processing. Upgrade path: move
`Store` to Room if the client list grows large.

`shortcut:` throttle is best-effort byte pacing per 1-second window,
not a token bucket.
