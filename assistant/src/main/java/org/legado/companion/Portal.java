package org.legado.companion;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URL;

import org.json.JSONException;
import org.json.JSONObject;

/** Foreground, single-use handshake. Never pass the pairing URL to the website. */
final class Portal {
    final Pairing pairing;
    private final Network network;
    String mode, host, target;
    int size;
    byte[] modules;

    static class Denied extends IOException {}

    Portal(Context context, Pairing pairing) throws IOException {
        if (pairing.pin == null) throw new IOException();
        this.pairing = pairing;
        network = Browser.LAB ? null : wifi(context, pairing.ip);
    }

    static Network wifi(Context context, String ip) throws IOException {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        InetAddress address = InetAddress.getByName(ip); // already validated as a decimal IPv4 literal
        for (Network net : manager.getAllNetworks()) {
            NetworkCapabilities caps = manager.getNetworkCapabilities(net);
            LinkProperties link = manager.getLinkProperties(net);
            if (link == null || caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
            for (LinkAddress local : link.getLinkAddresses()) {
                if (local.getAddress().equals(address)) throw new IOException();
            }
            for (android.net.RouteInfo route : link.getRoutes()) {
                if ((route.getGateway() == null || route.getGateway().isAnyLocalAddress()) &&
                    route.getDestination().getPrefixLength() > 0 &&
                    route.getDestination().contains(address)) return net;
            }
        }
        throw new IOException();
    }

    private JSONObject post(boolean confirm) throws IOException, JSONException {
        URL url = new URL(pairing.endpoint + (confirm ? "/confirm" : "/challenge"));
        HttpURLConnection http = (HttpURLConnection) (network == null ?
                url.openConnection(Proxy.NO_PROXY) : network.openConnection(url, Proxy.NO_PROXY));
        try {
            http.setRequestMethod("POST");
            http.setUseCaches(false);
            http.setInstanceFollowRedirects(false);
            http.setConnectTimeout(4000);
            http.setReadTimeout(confirm ? 18000 : 5000);
            http.setRequestProperty("Origin", pairing.endpoint);
            http.setRequestProperty("X-Kindle-Code", pairing.pin);
            if (confirm) http.setRequestProperty("X-Kindle-Receipt", "1");
            http.setDoOutput(true);
            http.setFixedLengthStreamingMode(0);
            http.getOutputStream().close();
            int status = http.getResponseCode();
            if (status == 403 || status == 410) throw new Denied();
            if (confirm && status == 204) return null; // older reader or a code entered on Kindle
            if (status != 200) throw new IOException();
            try (InputStream data = http.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[2048];
                for (int n; (n = data.read(buf)) != -1;) {
                    if (out.size() + n > (confirm ? 256 : 49152)) throw new IOException();
                    out.write(buf, 0, n);
                }
                return new JSONObject(out.toString("UTF-8"));
            }
        } finally {
            http.disconnect();
        }
    }

    Portal open() throws IOException, JSONException {
        JSONObject request = post(false);
        mode = request.getString("mode");
        host = request.getString("host");
        target = Pairing.checkTarget(request.getString("url"), host, Browser.LAB);
        if ("scan".equals(mode)) {
            size = request.getInt("size");
            modules = Base64.decode(request.getString("qr"), Base64.DEFAULT);
            if (size < 21 || size > 177 || size % 4 != 1 || modules.length != size * size)
                throw new IOException();
            for (byte bit : modules) if (bit != 0 && bit != 1) throw new IOException();
        } else if (!"code".equals(mode) && !"web".equals(mode)) throw new IOException();
        return this;
    }

    String confirm() throws IOException, JSONException {
        JSONObject reply = post(true);
        if ("code".equals(mode)) return "code";
        return reply == null ? "notified" : reply.getString("result");
    }
}
