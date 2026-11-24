package com.cretas.aims.service.intent;

import java.util.function.Supplier;

/** Server-assigned source for the synchronous recognition call chain. */
public enum IntentRecognitionSource {
    DIAGNOSTIC;

    private static final ThreadLocal<IntentRecognitionSource> CURRENT = new ThreadLocal<>();

    public <T> T during(Supplier<T> recognition) {
        IntentRecognitionSource previous = CURRENT.get();
        CURRENT.set(this);
        try {
            return recognition.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    public static boolean isDiagnostic() {
        return CURRENT.get() == DIAGNOSTIC;
    }
}
