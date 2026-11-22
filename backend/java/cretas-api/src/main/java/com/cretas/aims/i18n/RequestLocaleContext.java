package com.cretas.aims.i18n;

import okhttp3.Interceptor;
import okhttp3.Response;
import org.springframework.http.HttpHeaders;

import java.io.IOException;
import java.util.function.Supplier;

/** The resolved language for this execution, independent of JVM locale and servlet lifetime. */
public final class RequestLocaleContext {
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private RequestLocaleContext() {
    }

    public static String currentLanguage() {
        return SupportedLocale.factoryDefault(CURRENT.get());
    }

    public static boolean isBound() {
        return CURRENT.get() != null;
    }

    public static Scope bind(String language) {
        return install(SupportedLocale.factoryDefault(language));
    }

    public static Runnable capture(Runnable task) {
        String language = CURRENT.get();
        return () -> {
            try (Scope ignored = install(language)) {
                task.run();
            }
        };
    }

    public static <T> Supplier<T> captureSupplier(Supplier<T> task) {
        String language = CURRENT.get();
        return () -> {
            try (Scope ignored = install(language)) {
                return task.get();
            }
        };
    }

    private static Scope install(String language) {
        Scope scope = new Scope(CURRENT.get());
        set(language);
        return scope;
    }

    /** For synchronous OkHttp calls to the Python service. */
    public static Response forwardToPython(Interceptor.Chain chain) throws IOException {
        return chain.proceed(chain.request().newBuilder()
                .header(HttpHeaders.ACCEPT_LANGUAGE, currentLanguage()).build());
    }

    private static void set(String language) {
        if (language == null) CURRENT.remove();
        else CURRENT.set(language);
    }

    public static final class Scope implements AutoCloseable {
        private final String previous;

        private Scope(String previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            set(previous);
        }
    }
}
