package app.template.extension.gboard;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;

/**
 * Gboard also has no "view network connections" permission, and Android throws when an app asks
 * without it. These replace Gboard's own calls and always answer "offline".
 */
@SuppressWarnings({"unused", "deprecation"})
public final class NoNetwork {
    private NoNetwork() {
    }

    public static Network getActiveNetwork(ConnectivityManager m) {
        return null;
    }

    public static NetworkInfo getActiveNetworkInfo(ConnectivityManager m) {
        return null;
    }

    public static Network[] getAllNetworks(ConnectivityManager m) {
        return new Network[0];
    }

    public static NetworkCapabilities getNetworkCapabilities(ConnectivityManager m, Network n) {
        return null;
    }

    public static boolean isActiveNetworkMetered(ConnectivityManager m) {
        return true;
    }

    public static boolean bindProcessToNetwork(ConnectivityManager m, Network n) {
        return false;
    }

    public static void registerDefaultNetworkCallback(ConnectivityManager m, ConnectivityManager.NetworkCallback c) {
    }

    public static void registerNetworkCallback(ConnectivityManager m, NetworkRequest r, ConnectivityManager.NetworkCallback c) {
    }

    public static void unregisterNetworkCallback(ConnectivityManager m, ConnectivityManager.NetworkCallback c) {
    }

    /** Android 14+ refuses jobs that wait for a network when the app can't see networks. */
    public static int schedule(JobScheduler s, JobInfo job) {
        try {
            return s.schedule(job);
        } catch (SecurityException e) {
            return JobScheduler.RESULT_FAILURE;
        }
    }
}
