/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Bounded sort of two nonnegative integer fields and a flag; duplicate flags merge with OR. */
final class SortedRecordStore implements AutoCloseable {
    private record Run(Path path, long records) {}

    private final CoverageOptions options;
    private final SpillBudget budget;
    private final long[] buffer;
    // At most one run per level bounds files and merge memory, including after duplicate compaction.
    private final List<Run> levels = new ArrayList<>();
    private int size;
    private boolean bufferSorted = true;
    private Path directory;
    private long diskBytes;
    private boolean finished;

    SortedRecordStore(CoverageOptions options) {
        this(options, new SpillBudget(options.maxSpillBytes()));
    }

    SortedRecordStore(CoverageOptions options, SpillBudget budget) {
        this.options = options;
        this.budget = budget;
        buffer = new long[options.maxBufferedRecords()];
    }

    void add(int key, int number, boolean flag) throws IOException {
        if (finished) {
            throw new IllegalStateException("Records have already been sorted");
        }
        if (key < 0 || number <= 0) {
            throw new IllegalArgumentException("Record keys must be nonnegative and numbers must be positive");
        }
        long record = ((long) key << 32) | ((long) number << 1) | (flag ? 1 : 0);
        if (size == buffer.length) {
            compact();
            if (size == buffer.length) {
                int position = Arrays.binarySearch(buffer, 0, size, record & ~1L);
                position = position < 0 ? -position - 1 : position;
                if (position < size && (buffer[position] >>> 1) == (record >>> 1)) {
                    buffer[position] |= record & 1;
                    return;
                }
                if (!options.diskSpillEnabled()) {
                    throw new ResourceLimitException("Record buffer limit exceeded (" + buffer.length
                            + " records). Enable --disk-spill or increase --buffer-records.");
                }
                spill();
            }
        }
        buffer[size++] = record;
        bufferSorted = false;
    }

    Cursor sorted() throws IOException {
        if (finished) {
            throw new IllegalStateException("Records have already been sorted");
        }
        finished = true;
        compact();
        if (directory == null) {
            return new Cursor(buffer, size);
        }
        if (size > 0) {
            spill();
        }
        Run result = null;
        for (Run run : levels) {
            if (run != null) {
                result = result == null ? run : merge(result, run);
            }
        }
        return open(result);
    }

    static int key(long record) {
        return (int) (record >>> 32);
    }

    static int number(long record) {
        return (int) ((record & 0xffff_ffffL) >>> 1);
    }

    static boolean flag(long record) {
        return (record & 1) != 0;
    }

    private void compact() {
        if (bufferSorted) {
            return;
        }
        Arrays.sort(buffer, 0, size);
        int unique = 0;
        for (int i = 0; i < size; i++) {
            long value = buffer[i];
            if (unique > 0 && (buffer[unique - 1] >>> 1) == (value >>> 1)) {
                buffer[unique - 1] |= value & 1;
            } else {
                buffer[unique++] = value;
            }
        }
        size = unique;
        bufferSorted = true;
    }

    private void spill() throws IOException {
        Path path = newRun();
        Run run = new Run(path, size);
        try (DataOutputStream output = output(path)) {
            for (int i = 0; i < size; i++) {
                write(output, buffer[i]);
            }
        }
        size = 0;
        int level = 0;
        while (level < levels.size() && levels.get(level) != null) {
            run = merge(levels.get(level), run);
            levels.set(level++, null);
        }
        if (level == levels.size()) {
            levels.add(run);
        } else {
            levels.set(level, run);
        }
    }

    private Run merge(Run left, Run right) throws IOException {
        Path path = newRun();
        long records = 0;
        try (Cursor a = open(left); Cursor b = open(right); DataOutputStream output = output(path)) {
            boolean hasA = a.next();
            boolean hasB = b.next();
            long pending = -1;
            while (hasA || hasB) {
                long value;
                if (!hasB || (hasA && a.value() <= b.value())) {
                    value = a.value();
                    hasA = a.next();
                } else {
                    value = b.value();
                    hasB = b.next();
                }
                if (pending >= 0 && (pending >>> 1) != (value >>> 1)) {
                    write(output, pending);
                    records++;
                    pending = value;
                } else {
                    pending = pending < 0 ? value : pending | (value & 1);
                }
            }
            if (pending >= 0) {
                write(output, pending);
                records++;
            }
        }
        remove(left);
        remove(right);
        return new Run(path, records);
    }

    private Path newRun() throws IOException {
        if (directory == null) {
            directory = options.spillDirectory() == null
                    ? Files.createTempDirectory("jacoco-coverage-")
                    : Files.createTempDirectory(options.spillDirectory(), "jacoco-coverage-");
        }
        return Files.createTempFile(directory, "run-", ".bin");
    }

    private static DataOutputStream output(Path path) throws IOException {
        return new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path)));
    }

    private void write(DataOutputStream output, long value) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Interrupted while sorting records");
        }
        budget.reserve(Long.BYTES);
        diskBytes += Long.BYTES;
        output.writeLong(value);
    }

    private void remove(Run run) throws IOException {
        Files.delete(run.path());
        diskBytes -= run.records() * Long.BYTES;
        budget.release(run.records() * Long.BYTES);
    }

    private static Cursor open(Run run) throws IOException {
        return new Cursor(new DataInputStream(new BufferedInputStream(Files.newInputStream(run.path()))),
                run.records());
    }

    @Override
    public void close() throws IOException {
        if (directory == null) {
            return;
        }
        IOException failure = null;
        try (var paths = Files.list(directory)) {
            for (Path path : paths.toList()) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    if (failure == null) {
                        failure = e;
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
        }
        try {
            Files.deleteIfExists(directory);
        } catch (IOException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        if (failure != null) {
            throw failure;
        }
        budget.release(diskBytes);
        diskBytes = 0;
        directory = null;
    }

    static final class Cursor implements AutoCloseable {
        private final long[] memory;
        private final DataInputStream input;
        private long remaining;
        private int index;
        private long value;

        private Cursor(long[] memory, int size) {
            this.memory = memory;
            input = null;
            remaining = size;
        }

        private Cursor(DataInputStream input, long size) {
            memory = null;
            this.input = input;
            remaining = size;
        }

        boolean next() throws IOException {
            if (remaining == 0) {
                return false;
            }
            value = input == null ? memory[index++] : input.readLong();
            remaining--;
            return true;
        }

        long value() {
            return value;
        }

        @Override
        public void close() throws IOException {
            if (input != null) {
                input.close();
            }
        }
    }
}
