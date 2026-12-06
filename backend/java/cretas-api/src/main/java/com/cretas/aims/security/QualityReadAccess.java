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

    private QualityReadAccess() {
    }
}
