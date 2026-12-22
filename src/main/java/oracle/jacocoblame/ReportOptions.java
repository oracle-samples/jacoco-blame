/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

/** Analysis-wide retained metadata/row budgets and UTF-8 output budgets for both rendering APIs. */
public record ReportOptions(int maxMetadataCharacters, int maxRows, int maxAuthorFileMemberships,
                            long maxOutputBytes, long maxStringBytes) {
    public ReportOptions {
        if (maxMetadataCharacters <= 0 || maxRows <= 0 || maxAuthorFileMemberships <= 0
                || maxOutputBytes <= 0 || maxStringBytes <= 0) {
            throw new IllegalArgumentException("Report metadata, row, membership, and output limits must be positive");
        }
    }

    public static ReportOptions defaults() {
        return new ReportOptions(2_000_000, 100_000, 100_000, 16L << 20, 4L << 20);
    }
}
