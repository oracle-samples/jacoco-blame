/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Delimited UTF-8 records with a byte limit enforced before allocating a String. */
final class GitRecords {
    @FunctionalInterface
    interface Consumer {
        void accept(String record) throws IOException;
    }

    private GitRecords() {}

    static String capture(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maximum, 1024));
        byte[] buffer = new byte[1024];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (count > maximum - output.size()) {
                throw new ResourceLimitException("Git scalar output exceeds " + maximum + " bytes");
            }
            output.write(buffer, 0, count);
        }
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output.toByteArray())).toString();
    }

    static void read(InputStream input, int delimiter, int maximum, Consumer consumer) throws IOException {
        BufferedInputStream buffered = new BufferedInputStream(input);
        byte[] record = new byte[maximum];
        var decoder = StandardCharsets.UTF_8.newDecoder();
        int size = 0;
        int next;
        while ((next = buffered.read()) != -1) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Interrupted while parsing Git output");
            }
            if (next == delimiter) {
                consumer.accept(decoder.decode(ByteBuffer.wrap(record, 0, size)).toString());
                size = 0;
            } else {
                if (size == maximum) {
                    throw new ResourceLimitException("Git output record exceeds " + maximum
                            + " bytes. Increase --git-max-record-bytes.");
                }
                record[size++] = (byte) next;
            }
        }
        if (size != 0) {
            throw new IOException("Truncated Git output record");
        }
    }
}
