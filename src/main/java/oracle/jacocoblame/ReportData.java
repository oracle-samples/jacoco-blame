/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/** Immutable report model usable by build-tool adapters without rendering HTML. */
public record ReportData(Path xml, Path repository, String revision, Totals overall,
                         Totals assigned, Totals unresolved, List<Author> authors,
                         List<ResolvedFile> resolvedFiles, List<UnresolvedCoverage> unresolvedCoverage) {
    public ReportData {
        authors = List.copyOf(authors);
        resolvedFiles = List.copyOf(resolvedFiles);
        unresolvedCoverage = List.copyOf(unresolvedCoverage);
    }

    public record Totals(long covered, long missed) {
        public Totals {
            if (covered < 0 || missed < 0) {
                throw new IllegalArgumentException("Coverage counts must not be negative");
            }
        }

        public long total() {
            return covered + missed;
        }

        public double percentage() {
            return total() == 0 ? 0.0 : 100.0 * covered / total();
        }

        public Totals plus(Totals other) {
            return new Totals(covered + other.covered, missed + other.missed);
        }
    }

    public record Author(String name, Totals totals, Set<String> files) {
        public Author {
            files = Set.copyOf(files);
        }
    }

    /** Totals include all executable lines; attributedLines excludes unmatched line numbers. */
    public record ResolvedFile(String source, String repositoryFile, Totals totals, long attributedLines) {}

    public record UnresolvedCoverage(String source, String repositoryFile, String reason, Totals totals) {}
}
