/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

/** One live-data quota shared by coverage and blame sorters throughout an analysis. */
final class SpillBudget {
    private final long maximum;
    private long used;

    SpillBudget(long maximum) {
        this.maximum = maximum;
    }

    synchronized void reserve(long bytes) throws ResourceLimitException {
        if (bytes > maximum - used) {
            throw new ResourceLimitException("Temporary record storage limit exceeded ("
                    + maximum + " bytes). Increase --max-spill-bytes.");
        }
        used += bytes;
    }

    synchronized void release(long bytes) {
        used -= bytes;
    }
}
