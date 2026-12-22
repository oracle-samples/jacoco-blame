/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.MalformedInputException;

/** Counts encoded UTF-8 bytes before forwarding characters, including surrogate pairs across calls. */
final class BoundedUtf8Writer extends Writer {
    private final Writer output;
    private final long maximum;
    private final String option;
    private long used;
    private boolean highSurrogate;

    BoundedUtf8Writer(Writer output, long maximum, String option) {
        this.output = output;
        this.maximum = maximum;
        this.option = option;
    }

    @Override
    public void write(char[] value, int offset, int length) throws IOException {
        for (int i = offset; i < offset + length; i++) {
            count(value[i]);
        }
        output.write(value, offset, length);
    }

    @Override
    public void write(String value, int offset, int length) throws IOException {
        for (int i = offset; i < offset + length; i++) {
            count(value.charAt(i));
        }
        output.write(value, offset, length);
    }

    @Override
    public void write(int value) throws IOException {
        count((char) value);
        output.write(value);
    }

    private void count(char c) throws IOException {
        int bytes;
        if (highSurrogate) {
            if (!Character.isLowSurrogate(c)) {
                throw new MalformedInputException(1);
            }
            highSurrogate = false;
            bytes = 4;
        } else if (Character.isHighSurrogate(c)) {
            highSurrogate = true;
            return;
        } else if (Character.isLowSurrogate(c)) {
            throw new MalformedInputException(1);
        } else {
            bytes = c <= 0x7f ? 1 : c <= 0x7ff ? 2 : 3;
        }
        if (bytes > maximum - used) {
            throw new ResourceLimitException("Rendered HTML exceeds " + maximum
                    + " UTF-8 bytes. Increase " + option + ".");
        }
        used += bytes;
    }

    @Override
    public void flush() throws IOException {
        output.flush();
    }

    @Override
    public void close() throws IOException {
        try (output) {
            if (highSurrogate) {
                throw new MalformedInputException(1);
            }
        }
    }
}
