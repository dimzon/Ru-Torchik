package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;

import java.io.IOException;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Production probe transport: exact route, stage and timeout through NetworkClient. */
final class OkHttpProbeTransport implements MirrorProber.Transport {
    private final OkHttpClient client;
    private final Context context;

    OkHttpProbeTransport(OkHttpClient client, Context context) {
        this.client = client;
        this.context = context;
    }

    @Override
    public ProbeResponse execute(ProbeRequest request, Runnable onStart) throws IOException {
        Request httpRequest = new Request.Builder().url(request.url).get().build();
        Call call = NetworkClient.newMirrorCall(client, context, httpRequest, request.timeoutMs,
                request.address, MirrorProber.KVN_TLS.equals(request.stage), onStart);
        try (Response response = call.execute()) {
            ResponseBody body = response.body();
            return new ProbeResponse(response.code(), body == null ? "" : body.string());
        }
    }
}
