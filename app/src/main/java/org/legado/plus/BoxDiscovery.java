// SPDX-License-Identifier: AGPL-3.0-only
// Adapted 2026-12-28 for Legado plus from LanDiscoveryEngine.java by
// @jun3chou and LegadoBox contributors. See NOTICE.md for the source revision.
package org.legado.plus;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DNS-SD compatibility with https://github.com/jun3chou/LegadoBox
 * (android-app, cn.legadobox.companion.net.LanDiscoveryEngine.discoverNsd).
 * Discovery only displays candidates. BoxHub requires explicit selection before connecting.
 */
final class BoxDiscovery {
    interface Listener {
        void found(String name, String url);
        void done(String message);
    }

    private static final String TYPE = "_legadobox._tcp.";
    private static final String NO_WIFI = "请将手机和 Kindle 连到同一个 Wi-Fi 后重试";
    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger generation = new AtomicInteger();
    private Search active;

    BoxDiscovery(Context context) {
        app = context.getApplicationContext();
    }

    void start(Listener listener) {
        int id = generation.incrementAndGet();
        main.post(() -> {
            if (generation.get() != id) return;
            if (active != null) active.close();
            if ("org.legado.plus.lab".equals(app.getPackageName())) {
                listener.done("模拟环境已关闭局域网发现");
                return;
            }
            active = new Search(id, listener);
            active.begin();
        });
    }

    void stop() {
        int id = generation.incrementAndGet();
        Runnable close = () -> {
            if (generation.get() == id && active != null) active.close();
        };
        if (Looper.myLooper() == main.getLooper()) close.run();
        else main.post(close);
    }

    // Require a directly connected private IPv4 peer, excluding the phone
    // itself, the subnet ID and the broadcast address.
    private static boolean localPeer(LinkProperties link, InetAddress peer) {
        if (!(peer instanceof Inet4Address) || !peer.isSiteLocalAddress()) return false;
        int address = ByteBuffer.wrap(peer.getAddress()).getInt();
        boolean matches = false;
        for (LinkAddress local : link.getLinkAddresses()) {
            if (peer.equals(local.getAddress())) return false;
            int prefix = local.getPrefixLength();
            if (!(local.getAddress() instanceof Inet4Address) || prefix < 1 || prefix > 30) continue;
            int phone = ByteBuffer.wrap(local.getAddress().getAddress()).getInt();
            int mask = -1 << (32 - prefix);
            matches |= (address & mask) == (phone & mask) &&
                    (address & ~mask) != 0 && (address & ~mask) != ~mask;
        }
        return matches;
    }

    private final class Search implements NsdManager.DiscoveryListener {
        final int id;
        final ConnectivityManager connectivity = app.getSystemService(ConnectivityManager.class);
        final NsdManager nsd = app.getSystemService(NsdManager.class);
        final ArrayDeque<NsdServiceInfo> pending = new ArrayDeque<>();
        final Set<String> names = new HashSet<>(), devices = new HashSet<>();
        final Runnable timeout = () -> finish(devices.isEmpty()
                ? "未发现设备，请确认 Kindle 已开启 LegadoBox 并连接同一 Wi-Fi"
                : "发现 " + devices.size() + " 台设备");
        Listener listener;
        Network wifi;
        boolean browsing, resolving;

        Search(int id, Listener listener) {
            this.id = id;
            this.listener = listener;
        }

        boolean current() {
            return active == this && generation.get() == id;
        }

        LinkProperties wifiLink() {
            if (wifi == null || !wifi.equals(connectivity.getActiveNetwork())) return null;
            NetworkCapabilities caps = connectivity.getNetworkCapabilities(wifi);
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null;
            return connectivity.getLinkProperties(wifi);
        }

        void begin() {
            try {
                if (connectivity != null) wifi = connectivity.getActiveNetwork();
                if (wifiLink() == null) { finish(NO_WIFI); return; }
                if (nsd == null) { finish("系统不支持局域网发现"); return; }
                if (Build.VERSION.SDK_INT >= 33) {
                    nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, wifi, main::post, this);
                } else {
                    nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, this);
                }
                browsing = true;
                main.postDelayed(timeout, 5000);
            } catch (RuntimeException unavailable) {
                finish("无法启动设备发现，请检查网络后重试");
            }
        }

        void finish(String message) {
            if (!current()) return;
            Listener recipient = listener;
            close();
            recipient.done(message);
        }

        void close() {
            active = null;
            listener = null;
            main.removeCallbacks(timeout);
            pending.clear();
            names.clear();
            devices.clear();
            if (browsing) {
                try { nsd.stopServiceDiscovery(this); } catch (RuntimeException ignored) {}
            }
            if (resolving && Build.VERSION.SDK_INT >= 34) {
                try { nsd.stopServiceResolution(resolver); } catch (RuntimeException ignored) {}
            }
        }

        @Override public void onDiscoveryStarted(String type) {}
        @Override public void onServiceLost(NsdServiceInfo info) {}
        @Override public void onStartDiscoveryFailed(String type, int error) {
            main.post(() -> { browsing = false; finish("未能启动设备发现，请稍后重试"); });
        }
        @Override public void onDiscoveryStopped(String type) {
            main.post(() -> { browsing = false; finish("已停止查找设备"); });
        }
        @Override public void onStopDiscoveryFailed(String type, int error) {
            main.post(() -> finish("设备发现已中断，请稍后重试"));
        }
        @Override public void onServiceFound(NsdServiceInfo info) {
            main.post(() -> {
                if (!current() || names.size() >= 32 || !names.add(info.getServiceName())) return;
                pending.add(info);
                resolveNext();
            });
        }

        // Older Android resolvers only accept one outstanding request.
        @SuppressWarnings("deprecation")
        void resolveNext() {
            while (current() && !resolving && !pending.isEmpty()) {
                try {
                    nsd.resolveService(pending.remove(), resolver);
                    resolving = true;
                } catch (RuntimeException ignored) { /* Skip malformed advertisements. */ }
            }
        }

        // Discovery and resolution must have distinct listener identities.
        final NsdManager.ResolveListener resolver = new NsdManager.ResolveListener() {
            @Override public void onResolveFailed(NsdServiceInfo info, int error) {
                main.post(() -> { resolving = false; resolveNext(); });
            }

            @Override public void onServiceResolved(NsdServiceInfo info) {
                main.post(() -> {
                    if (!current()) return;
                    resolving = false;
                    LinkProperties link;
                    try { link = wifiLink(); } catch (SecurityException denied) { link = null; }
                    if (link == null) { finish(NO_WIFI); return; }
                    display(info, link);
                    resolveNext();
                });
            }
        };

        @SuppressWarnings("deprecation")
        void display(NsdServiceInfo info, LinkProperties link) {
            if (Build.VERSION.SDK_INT >= 33 && info.getNetwork() != null && !wifi.equals(info.getNetwork())) return;
            int port = info.getPort();
            if (port < 1 || port > 65535) return;
            InetAddress peer = Build.VERSION.SDK_INT >= 34
                    ? info.getHostAddresses().stream().filter(ip -> localPeer(link, ip)).findFirst().orElse(null)
                    : info.getHost();
            if (!localPeer(link, peer)) return;
            String url = "http://" + peer.getHostAddress() + ":" + port;
            if (!devices.add(url)) return;
            String name = info.getServiceName();
            if (name != null) name = name.replaceAll("[\\p{C}\\p{Z}]+", " ").trim();
            if (name == null || name.isEmpty() || name.length() > 64) name = "LegadoBox";
            listener.found(name, url);
        }
    }
}
