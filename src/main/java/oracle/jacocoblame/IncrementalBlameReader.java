/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads commit metadata once and preserves the possibly unordered ranges emitted by Git. */
final class IncrementalBlameReader {
    private static final Pattern HEADER = Pattern.compile("([0-9a-f]{40,64}) ([0-9]+) ([0-9]+) ([0-9]+)");
    private final GitOptions options;
    private final GitMetadata metadata;
    private final BlameRanges ranges;
    private final Map<String, Integer> commits = new HashMap<>();
    private final Map<String, Integer> authors = new HashMap<>();
    private String commit;
    private Integer author;
    private int start;
    private int end;

    IncrementalBlameReader(GitOptions options, BlameRanges ranges) {
        this.options = options;
        this.ranges = ranges;
        metadata = new GitMetadata(options);
    }

    void read(InputStream input) throws IOException {
        GitRecords.read(input, '\n', options.maxRecordBytes(), this::record);
        if (commit != null) {
            throw new IOException("Incomplete Git blame entry");
        }
    }

    private void record(String line) throws IOException {
        Matcher header = HEADER.matcher(line);
        if (header.matches()) {
            if (commit != null) {
                throw new IOException("Unterminated Git blame entry");
            }
            positive(header.group(2));
            start = positive(header.group(3));
            int count = positive(header.group(4));
            long last = (long) start + count - 1;
            if (last > Integer.MAX_VALUE) {
                throw new IOException("Git blame range exceeds supported line numbers");
            }
            end = (int) last;
            commit = header.group(1);
            author = commits.get(commit);
        } else if (commit == null) {
            throw new IOException("Expected Git blame range header");
        } else if (line.startsWith("author ")) {
            String name = line.substring(7);
            if (name.isBlank()) {
                throw new IOException("Empty Git blame author");
            }
            Integer id = authors.get(name);
            if (id == null) {
                metadata.add(name);
                id = ranges.addAuthor(name);
                authors.put(name, id);
            }
            if (author != null && !author.equals(id)) {
                throw new IOException("Inconsistent Git blame author metadata");
            }
            author = id;
            if (!commits.containsKey(commit)) {
                metadata.add(commit);
                commits.put(commit, id);
            }
        } else if (line.startsWith("filename ")) {
            if (author == null) {
                throw new IOException("Missing Git blame author metadata");
            }
            ranges.add(start, end, author);
            commit = null;
            author = null;
        }
    }

    private static int positive(String value) throws IOException {
        try {
            int number = Integer.parseInt(value);
            if (number > 0) {
                return number;
            }
        } catch (NumberFormatException e) {
            throw new IOException("Invalid Git blame line number", e);
        }
        throw new IOException("Git blame line numbers and counts must be positive");
    }
}
