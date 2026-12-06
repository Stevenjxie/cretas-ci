package com.cretas.aims.security;

/**
 * Permission pair for reading quality-inspection-derived data (inspection records, statistics, trends,
 * disposition history / pending lists, special-approval reads). Either code admits the reader.
 *
 * <p>One source for every such {@code @RequirePermission}: ProcessingController and
 * QualityDispositionController reference these constants, and the read contract tests pin the set.</p>
 */
public final class QualityReadAccess {

    public static final String READ = "quality:read";
    public static final String READ_WRITE = "quality:read_write";
    /** Any-of set for AI tools ({@code getRequiredPermissions}); same pair as the HTTP annotations. */
    public static final java.util.Set<String> PERMISSIONS = java.util.Set.of(READ, READ_WRITE);
    /** AI write tools on quality data (release / execute inspection): read_write only, same as the App's quality writes. */
    public static final java.util.Set<String> WRITE_PERMISSIONS = java.util.Set.of(READ_WRITE);

    private QualityReadAccess() {
    }
}
