package dev.adrialemany.resonode;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Build;
import android.content.IntentFilter;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;

import java.util.HashSet;
import java.util.Set;

public class NetworkReceiver extends BroadcastReceiver {

    private final ConnectivityListener listener;
    private ConnectivityManager.NetworkCallback networkCallback;

    public interface ConnectivityListener {
        void onNetworkChanged(boolean isConnected);
    }

    public NetworkReceiver(ConnectivityListener listener) {
        this.listener = listener;
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (listener != null) {
            listener.onNetworkChanged(isConnected(context));
        }
    }

    public void start(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            context.registerReceiver(this, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
            return;
        }

        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final Set<Network> networks = new HashSet<>();

        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                mainHandler.post(() -> { networks.add(network); report(); });
            }

            @Override
            public void onLost(Network network) {
                mainHandler.post(() -> { networks.remove(network); report(); });
            }

            private void report() {
                if (networkCallback == this && listener != null) {
                    listener.onNetworkChanged(!networks.isEmpty());
                }
            }
        };

        NetworkRequest request = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        cm.registerNetworkCallback(request, networkCallback);

        if (!isConnected(context) && listener != null) listener.onNetworkChanged(false);
    }

    public void stop(Context context) {
        if (networkCallback == null) {
            context.unregisterReceiver(this);
            return;
        }
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        cm.unregisterNetworkCallback(networkCallback);
        networkCallback = null;
    }

    public static boolean isConnected(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                for (Network network : cm.getAllNetworks()) {
                    NetworkCapabilities capabilities = cm.getNetworkCapabilities(network);
                    if (capabilities != null
                            && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                        return true;
                    }
                }
                return false;
            } else {
                @SuppressWarnings("deprecation")
                NetworkInfo activeNetwork = cm.getActiveNetworkInfo();
                return activeNetwork != null && activeNetwork.isConnected();
            }
        } catch (Exception e) {
            return false;
        }
    }
}