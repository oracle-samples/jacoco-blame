/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Sorts incremental blame ranges without expanding them into per-line author records. */
final class BlameRanges implements AutoCloseable {
    // Two aligned integer streams reuse the same bounded sorter and shared live spill quota.
    private final SortedRecordStore ends;
    private final SortedRecordStore authorIds;
    private final List<String> authors = new ArrayList<>();
    private SortedRecordStore.Cursor endCursor;
    private SortedRecordStore.Cursor authorCursor;
    private boolean available;
    private int start;
    private int end;
    private int author;
    private int previousEnd;
    private int lastRequested;

    BlameRanges(CoverageOptions options, SpillBudget budget) {
        ends = new SortedRecordStore(options, budget);
        authorIds = new SortedRecordStore(options, budget);
    }

    int addAuthor(String name) {
        authors.add(name);
        return authors.size() - 1;
    }

    void add(int start, int end, int author) throws IOException {
        if (start <= 0 || end < start || author < 0 || author >= authors.size()) {
            throw new IOException("Invalid Git blame range");
        }
        ends.add(start, end, false);
        authorIds.add(start, author + 1, false);
    }

    void prepare() throws IOException {
        endCursor = ends.sorted();
        authorCursor = authorIds.sorted();
        advance();
    }

    String authorAt(int line) throws IOException {
        if (line < lastRequested) {
            throw new IllegalArgumentException("Coverage lines must be requested in ascending order");
        }
        lastRequested = line;
        while (available && end < line) {
            advance();
        }
        return available && start <= line ? authors.get(author) : null;
    }

    /** Validate ranges after the last requested coverage line as well. */
    void drain() throws IOException {
        while (available) {
            advance();
        }
    }

    private void advance() throws IOException {
        boolean hasEnd = endCursor.next();
        boolean hasAuthor = authorCursor.next();
        if (hasEnd != hasAuthor) {
            throw new IOException("Mismatched Git blame range records");
        }
        available = hasEnd;
        if (!available) {
            return;
        }
        start = SortedRecordStore.key(endCursor.value());
        end = SortedRecordStore.number(endCursor.value());
        author = SortedRecordStore.number(authorCursor.value()) - 1;
        if (start != SortedRecordStore.key(authorCursor.value()) || start != (long) previousEnd + 1
                || end < start || author < 0 || author >= authors.size()) {
            throw new IOException("Invalid, overlapping, or incomplete Git blame ranges");
        }
        previousEnd = end;
    }

    @Override
    public void close() throws IOException {
        SortedRecordStore.Cursor a = endCursor;
        SortedRecordStore.Cursor b = authorCursor;
        // Reverse close order releases readers before removing their underlying spill files.
        try (ends; authorIds; a; b) {
            // All resources must be attempted even if an earlier close fails.
        }
    }
}
