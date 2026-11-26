package com.bbflight.background_downloader;

import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

/** Shared by WorkManager and user-initiated jobs on Android 9 and later. */
public final class DownloadNetworkPolicy {
    private DownloadNetworkPolicy() {}

    public static NetworkRequest request(boolean wifiOnly) {
        // Media may be reachable even when an OS connectivity-check host is
        // blocked. Require internet capability, not OS network validation.
        NetworkRequest.Builder builder = new NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
        if (wifiOnly) {
            builder.addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        }
        return builder.build();
    }
}
