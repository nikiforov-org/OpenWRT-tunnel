# XTunnel (Android)

An Android app that sends the phone's traffic through the xray server of a router running
[`luci-app-xtunnel`](../luci-app-xtunnel/README.md), the way the router's own client sends its LAN through
one: the same three transports (TCP + XTLS-Vision, XHTTP, Hysteria2), the fastest link active, a split list.
Android 8.0 or newer.

## What it does

- **The tunnel.** The app is a VPN (Android's `VpnService`): every app's connections go into the TUN
  interface, and xray (inside the app, `libxtunnel.so`) sends them on. The private networks the phone is in
  (Wi-Fi at home, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16 and the like) are reached directly. IPv6 is
  refused and names resolve to IPv4 addresses only, as the router's client turns IPv6 off for its LAN.
- **Profiles.** A profile holds the links of one server, one per transport, as its **XTunnel → Server** page
  gives them, and what goes through it: **Everything**, **Only what is in the list** or **Everything except the
  list** (the split modes of the router's client); the rest goes directly. **One profile works at a time**: the
  one that is on (turning one on turns the others off). The app comes with profiles built in (see
  [Building](#building)); more are added from the QR codes of a server page: **Add from a QR code** opens the
  camera, each code read goes into the profile of its name (the page names the links `NAME`, `NAME-xhttp`,
  `NAME-hysteria2`), so scanning the three codes of one profile fills one profile. Tapping a profile chooses what
  goes through it; a long press removes it.
- **The active link.** *Choose the fastest link automatically* (on by default): after every start of the
  tunnel each link of the profile downloads 2 MB from the server's own site through itself alone
  (`https://127.0.0.1/cgi-bin/speed` on the server, the page the router's client measures too), one link
  after the other, and the fastest becomes active, without a restart (the same links are not measured again
  within 10 minutes). While the screen is on, the active link gets a one-byte request every minute; when it
  does not answer within 10 s, the other links get the same request and the first to answer becomes active.
  The measurement is repeated every hour off metered networks (Wi-Fi), and **Measure now** runs it at once.
  With the automatic choice off, the link tapped in the list is used, strictly that one. A measurement costs
  about 2 MB per link, also on mobile data after a start.
- **The kill switch.** From the start until **Disconnect** the TUN interface stays, whatever xray does: what
  the profile carries goes through its links or nowhere (while they fail it is refused, never sent directly),
  and while xray does not run (no profile on, a failed start) nothing passes at all; the start is tried again
  every minute, at a change of the network and of the settings. Before the app runs and while it restarts only
  Android can block: Settings → Network → VPN → XTunnel, *Always-on VPN* and *Block connections without VPN*
  (**Open the VPN settings**; the page shows whether Android blocks). Android lets apps with the system
  permission `CONNECTIVITY_USE_RESTRICTED_NETWORKS` (Google Play services) bind sockets past any VPN, the
  blocking included.
- **The list.** Own entries (domains with their subdomains, subnets) and sources, text lists fetched through
  the tunnel once it is on and then daily (one domain or IPv4 subnet per line; v2fly's domain-list-community
  format with `include:`), as the router's client has them; **Edit the list** changes them, **Defaults** puts
  back those built in (the router client's Russian list: ru, su, рф, the IPv4 subnets of Russia from ipverse,
  v2fly's `category-ru`). The domains are matched by the name a connection carries (TLS, HTTP, QUIC).
- **DNS.** The phone's DNS is answered by xray: the names of the list through the list's resolvers while the
  profile carries the list (all asked at once through the tunnel), the other names through their resolvers
  (1.1.1.1 by default) while the profile carries them, else through the phone's own resolver; the names of
  the servers always through the phone's own resolver.
- **Wi-Fi sharing.** Android sends the traffic of its own hotspot past VPN apps (tethering takes the system
  default network, which is never a VPN). *Share through a Wi-Fi network of XTunnel* makes a Wi-Fi Direct group
  with the phone as its owner while the tunnel is on: a WPA2 network with the name and password the page
  shows (with a QR code to join), and a proxy on the group's address, port 1080 (HTTP and SOCKS5 with UDP).
  Devices join the network and set the proxy in its settings; Android forwards nothing else from the group,
  so their traffic goes by the rules of the profile, the kill switch included. Names a device asks for that
  no domain rule takes are resolved and matched against the subnets of the list. The private networks are
  reached directly, the phone's own addresses refused. Wi-Fi has to be on.
- **When the network changes** (Wi-Fi ↔ mobile data), xray is restarted, so that no connection made
  through the old network stays in use, and the active link is checked.
- The notification shows the active link and what goes through it and has **Disconnect**.
- **Log** shows what the app did (`app.log`: starts, measurements, decisions, list fetches, local time) and
  xray's error log (UTC).

## Building

On the Mac, with Go 1.26, a JDK 17 or newer (Homebrew's `openjdk@17` by default), python3, git and curl:

```sh
./xtunnel-android/build.sh
PROFILES='asus_rt-ax59u:except zte_mf286r:all' ./xtunnel-android/build.sh    # other profiles built in
```

The APKs go to `dist/xtunnel-android/`: `XTunnel-VERSION-arm64-v8a.apk` for phones,
`-armeabi-v7a` for 32-bit ones, `-x86_64` for the emulator.

- `libxtunnel.so` is xray from the same pinned source as [`xtunnel-core`](../xtunnel-core): the module
  `xtunnel-core/prepare.py` makes, with the TUN inbound kept, and the package `core/` (the JNI calls, the
  control protocol of `xtunnel-core/src/control` for the running instance, the requests `measure` and
  `fetch` through one outbound, the socks inbound for the proxy of the Wi-Fi network). It is built with the
  NDK for each ABI.
- The profiles built in: one per entry `DEVICE:MODE[:duckdns]` of `PROFILES` (default
  `asus_rt-ax59u:except zte_mf286r:list:duckdns radxa_e20c:list:duckdns`), the first server profile of
  `config/devices/DEVICE/.env` (`SERVER_PROFILE`) with its links built as that router's Server page builds
  them; `MODE` is what goes through it (`all`, `list`, `except`), `duckdns` puts the device's DuckDNS name
  (`DDNS_DUCKDNS_HOST`) in the links instead of `link_host` or the site's domain. The first profile is on.
  **The APKs hold those servers' keys: do not publish them.**
- The list and the resolvers built in: the entries and sources luci-app-xtunnel's client ships
  (`luci-app-xtunnel/root/etc/config/xtunnel-client`) and its resolver for the other names; for the names of
  the list the resolvers of the client of `LIST_DNS_DEVICE` (default `asus_rt-ax59u`, `CLIENT_RESOLVER`).
- The signing key is `config/android/xtunnel.p12`, made at the first build (its password in
  `config/android/keystore.env`). Android installs an update only when it is signed with the same key:
  keep the file.
- Everything the build needs (the Android SDK and NDK, Gradle, Go's caches, the xray source, the work
  directory) is on the volume `/Volumes/XTunnelBuild`, an APFS sparse image at
  `build/xtunnel-build.sparsebundle`, attached by the script when it is not (`TOOLS=` for another place).

## Size and memory

The APK for arm64-v8a is 25.5 MB: `libxtunnel.so` (25.4 MB) is stored uncompressed and page-aligned, so
Android maps it from the APK and does not extract a second copy. In the Android 16 emulator the app's process
with the tunnel on took 60-63 MB (PSS) without the list and 67-81 MB with it (8690 subnets and 2458 domains in
xray's routing).

## Installing

Copy the APK to the phone and open it (Android asks to allow installing from that app), or with USB
debugging on:

```sh
adb install -r dist/xtunnel-android/XTunnel-1.0.0-arm64-v8a.apk
```

Open **XTunnel**, tap the round button and allow the VPN connection. For the kill switch also while the app
does not run: **Open the VPN settings** → XTunnel → *Always-on VPN* and *Block connections without VPN*.
