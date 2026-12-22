/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.time.Duration;
import java.util.Objects;

/** Per-command output limits and bounds on retained tree/blame metadata. */
public record GitOptions(long maxStdoutBytes, long maxStderrBytes, int maxDiagnosticBytes,
                         Duration commandTimeout, int maxRecordBytes,
                         int maxMetadataEntries, int maxMetadataCharacters) {
    public GitOptions {
        Objects.requireNonNull(commandTimeout, "commandTimeout");
        if (maxStdoutBytes <= 0 || maxStderrBytes <= 0 || maxDiagnosticBytes <= 0
                || maxRecordBytes <= 0 || maxMetadataEntries <= 0 || maxMetadataCharacters <= 0) {
            throw new IllegalArgumentException("Git byte, record, and metadata limits must be positive");
        }
        if (commandTimeout.isNegative() || commandTimeout.isZero()) {
            throw new IllegalArgumentException("Git command timeout must be positive");
        }
        try {
            commandTimeout.toNanos();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Git command timeout is too large", e);
        }
    }

    public static GitOptions defaults() {
        return new GitOptions(64L << 20, 1L << 20, 64 << 10, Duration.ofSeconds(60),
                16 << 10, 100_000, 2_000_000);
    }
}
