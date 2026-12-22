package app.template.extension.gboard;

import android.net.Uri;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URL;
import java.net.UnknownHostException;

/**
 * Gboard has no internet permission in this build. Everything it still tries to open is pointed at a
 * dead local address, so it fails like an ordinary network error instead of a permission crash.
 */
@SuppressWarnings("unused")
public final class NetGuard {
    private static final String BLOCKED = "https://127.0.0.1:9/blocked";
    private static volatile long lastNote;

    private NetGuard() {
    }

    /** Hook: URL string given to an HTTP client. */
    public static String url(String url) {
        note(url);
        return BLOCKED;
    }

    /** Hook: URL object about to be opened. Files inside the app (file:, jar:) still open. */
    public static URL url(URL url) {
        if (url == null) return null;
        String scheme = url.getProtocol();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme) && !"ftp".equalsIgnoreCase(scheme)) {
            return url;
        }
        note(url.toString());
        try {
            return new URL(BLOCKED);
        } catch (Throwable t) {
            return url;
        }
    }

    /** Hook: raw socket connect. Only loopback is allowed. */
    public static SocketAddress address(SocketAddress a) {
        if (a instanceof InetSocketAddress) {
            InetSocketAddress s = (InetSocketAddress) a;
            InetAddress ip = s.getAddress();
            if (ip != null && ip.isLoopbackAddress()) return a;
        }
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 9);
    }

    /** Hook: host name given to SocketFactory.createSocket. */
    public static String host(String h) {
        return h == null || local(h) ? h : "127.0.0.1";
    }

    /** Hook: address given to SocketFactory.createSocket. */
    public static InetAddress addr(InetAddress a) {
        return a == null || a.isLoopbackAddress() ? a : InetAddress.getLoopbackAddress();
    }

    /** Hook: InetAddress.getByName. Android throws a SecurityException here without the permission. */
    public static InetAddress byName(String h) throws UnknownHostException {
        if (h == null || local(h)) return InetAddress.getLoopbackAddress();
        throw new UnknownHostException(h);
    }

    /** Hook: InetAddress.getAllByName. */
    public static InetAddress[] allByName(String h) throws UnknownHostException {
        return new InetAddress[]{byName(h)};
    }

    private static boolean local(String h) {
        return "localhost".equals(h) || h.startsWith("127.") || "::1".equals(h);
    }

    private static void note(String url) {
        long now = System.currentTimeMillis();
        if (now - lastNote < 500) return;
        lastNote = now;
        try {
            // Host and path only, never the query.
            Uri u = Uri.parse(url);
            VoiceDiagnostics.note("net blocked: " + u.getScheme() + "://" + u.getHost() + u.getPath());
        } catch (Throwable ignored) {
        }
    }
}
