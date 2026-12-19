package com.cretas.aims.client;

import okhttp3.Call;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Per-request handle; cancellation before socket creation is retained. */
public class HttpCallCancellation {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicReference<Call> active = new AtomicReference<>();

    public void cancel() {
        cancelled.set(true);
        Call call = active.get();
        if (call != null) call.cancel();
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public void attach(Call call) {
        active.set(call);
        if (cancelled.get()) call.cancel();
    }

    public void detach(Call call) {
        active.compareAndSet(call, null);
    }
}
