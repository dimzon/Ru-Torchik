package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;

import com.github.dimzon.rutorushka.tv.kvn.KvnProxy;

import java.net.InetAddress;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/** One way of executing a Rutor request. */
public interface RequestStrategy {
    Call newCall(Request request, int timeoutMs, String pinnedHost, InetAddress address);

    String name();
}

/** Normal path: the client built from the user's current settings. */
final class DirectRequestStrategy implements RequestStrategy {
    private final NetworkClient networkClient;

    DirectRequestStrategy(NetworkClient networkClient) {
        this.networkClient = networkClient;
    }

    @Override
    public Call newCall(Request request, int timeoutMs, String pinnedHost, InetAddress address) {
        return networkClient.newCall(request, timeoutMs, pinnedHost, address);
    }

    @Override
    public String name() {
        return "direct";
    }
}

/** Fallback path: a client with KVN forced on. */
final class KvnRequestStrategy implements RequestStrategy {
    private final NetworkClient networkClient;
    private final Context context;

    KvnRequestStrategy(NetworkClient networkClient, Context context) {
        this.networkClient = networkClient;
        this.context = context;
    }

    @Override
    public Call newCall(Request request, int timeoutMs, String pinnedHost, InetAddress address) {
        OkHttpClient client = networkClient.kvnClient();
        if (networkClient.currentConfig().mode != NetworkSettings.NetworkMode.OFF) {
            return NetworkClient.newCall(client, request, timeoutMs, pinnedHost, address);
        }
        // The local proxy resolves the host itself, so pinned addresses are ignored here.
        OkHttpClient proxied = client.newBuilder().proxy(KvnProxy.get(context)).build();
        return NetworkClient.newCall(proxied, request, timeoutMs, null, null);
    }

    @Override
    public String name() {
        return "kvn";
    }
}
