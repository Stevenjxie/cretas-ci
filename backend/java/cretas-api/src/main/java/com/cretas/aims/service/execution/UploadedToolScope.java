package com.cretas.aims.service.execution;

/** Set only by a server-owned upload entry; never trust a request context flag. */
public final class UploadedToolScope implements AutoCloseable {
    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();
    private final Boolean previous;
    private UploadedToolScope() { previous = ACTIVE.get(); ACTIVE.set(true); }
    public static UploadedToolScope open() { return new UploadedToolScope(); }
    public static boolean active() { return Boolean.TRUE.equals(ACTIVE.get()); }
    @Override public void close() { if (previous == null) ACTIVE.remove(); else ACTIVE.set(previous); }
}
