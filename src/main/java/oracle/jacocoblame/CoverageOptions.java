/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.nio.file.Path;

/**
 * Shared sorting and spill settings for coverage records and incremental Git blame ranges.
 *
 * @param maxBufferedRecords maximum number of eight-byte records in each sorting buffer
 * @param diskSpillEnabled whether full buffers may spill to temporary files
 * @param spillDirectory existing parent directory, or null to use java.io.tmpdir
 * @param maxSpillBytes maximum shared live spill data bytes, including merge inputs and output
 */
public record CoverageOptions(int maxBufferedRecords, boolean diskSpillEnabled,
                              Path spillDirectory, long maxSpillBytes) {
    public static final int DEFAULT_BUFFER_RECORDS = 65_536;
    public static final long DEFAULT_MAX_SPILL_BYTES = 1L << 30;

    public CoverageOptions {
        if (maxBufferedRecords <= 0) {
            throw new IllegalArgumentException("maxBufferedRecords must be positive");
        }
        if (maxSpillBytes <= 0) {
            throw new IllegalArgumentException("maxSpillBytes must be positive");
        }
    }

    /** A null spillDirectory uses java.io.tmpdir. Disk spill is disabled by default. */
    public static CoverageOptions defaults() {
        return new CoverageOptions(DEFAULT_BUFFER_RECORDS, false, null, DEFAULT_MAX_SPILL_BYTES);
    }
}
