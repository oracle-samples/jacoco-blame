/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PushbackInputStream;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A streaming lexical size guard, not an XML parser. StAX still validates all XML syntax/entities.
 * No token is accumulated here; quotes and comment/CDATA/PI delimiters only identify size boundaries.
 */
final class XmlTokenReader extends Reader {
    private enum Mode { TEXT, OPEN, TAG, DECLARATION, COMMENT, CDATA, PI }
    private static final Pattern ENCODING = Pattern.compile("\\sencoding\\s*=\\s*(['\"])([A-Za-z][A-Za-z0-9._-]*)\\1");
    private final Reader input;
    private final XmlOptions options;
    private final StringBuilder opening = new StringBuilder(9);
    private Mode mode = Mode.TEXT;
    private int tokenCharacters;
    private int attributeCharacters;
    private char quote;
    private char previous;
    private char beforePrevious;
    private ResourceLimitException limitFailure;

    XmlTokenReader(Reader input, XmlOptions options) {
        this.input = input;
        this.options = options;
    }

    static XmlTokenReader open(Path file, XmlOptions options) throws IOException {
        PushbackInputStream bytes = new PushbackInputStream(Files.newInputStream(file),
                Math.max(8, options.maxTokenCharacters()));
        try {
            byte[] prefix = bytes.readNBytes(4);
            int skip = 0;
            Charset encoding = null;
            if (matches(prefix, 0, 0, 0xfe, 0xff)) {
                encoding = Charset.forName("UTF-32BE");
                skip = 4;
            } else if (matches(prefix, 0xff, 0xfe, 0, 0)) {
                encoding = Charset.forName("UTF-32LE");
                skip = 4;
            } else if (matches(prefix, 0xef, 0xbb, 0xbf)) {
                encoding = StandardCharsets.UTF_8;
                skip = 3;
            } else if (matches(prefix, 0xfe, 0xff)) {
                encoding = StandardCharsets.UTF_16BE;
                skip = 2;
            } else if (matches(prefix, 0xff, 0xfe)) {
                encoding = StandardCharsets.UTF_16LE;
                skip = 2;
            } else if (matches(prefix, 0, 0, 0, '<')) {
                encoding = Charset.forName("UTF-32BE");
            } else if (matches(prefix, '<', 0, 0, 0)) {
                encoding = Charset.forName("UTF-32LE");
            } else if (prefix.length == 4 && prefix[0] == 0 && prefix[1] == '<' && prefix[2] == 0) {
                encoding = StandardCharsets.UTF_16BE;
            } else if (prefix.length == 4 && prefix[0] == '<' && prefix[1] == 0 && prefix[3] == 0) {
                encoding = StandardCharsets.UTF_16LE;
            } else if (matches(prefix, 0x4c, 0x6f, 0xa7, 0x94)) {
                encoding = Charset.forName("IBM037");
            }
            bytes.unread(prefix, skip, prefix.length - skip);
            if (encoding == null) {
                encoding = declaredEncoding(bytes, options.maxTokenCharacters());
            }
            return new XmlTokenReader(new InputStreamReader(bytes, encoding.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)), options);
        } catch (IOException | RuntimeException | Error e) {
            try {
                bytes.close();
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    private static Charset declaredEncoding(PushbackInputStream input, int maximum) throws IOException {
        byte[] first = input.readNBytes(6);
        input.unread(first);
        if (first.length != 6 || !new String(first, 0, 5, StandardCharsets.US_ASCII).equals("<?xml")
                || " \t\r\n".indexOf(first[5]) < 0) {
            return StandardCharsets.UTF_8;
        }
        ByteArrayOutputStream declaration = new ByteArrayOutputStream(Math.min(maximum, 256));
        int previous = -1;
        int next;
        while ((next = input.read()) != -1) {
            if (declaration.size() == maximum) {
                throw tokenLimit(maximum);
            }
            declaration.write(next);
            if (previous == '?' && next == '>') {
                break;
            }
            previous = next;
        }
        byte[] prefix = declaration.toByteArray();
        input.unread(prefix);
        Matcher encoding = ENCODING.matcher(new String(prefix, StandardCharsets.US_ASCII));
        if (!encoding.find()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(encoding.group(2));
        } catch (IllegalArgumentException e) {
            throw new IOException("Unsupported XML encoding", e);
        }
    }

    private static boolean matches(byte[] bytes, int... expected) {
        if (bytes.length < expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if ((bytes[i] & 0xff) != expected[i]) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int read(char[] buffer, int offset, int length) throws IOException {
        if (limitFailure != null) {
            throw limitFailure;
        }
        int count = input.read(buffer, offset, Math.min(length, 4096));
        try {
            for (int i = 0; i < count; i++) {
                accept(buffer[offset + i]);
            }
        } catch (ResourceLimitException e) {
            limitFailure = e;
            throw e;
        }
        return count;
    }

    // Some StAX versions discard an IOException's cause while wrapping read failures.
    ResourceLimitException limitFailure() {
        return limitFailure;
    }

    private void accept(char c) throws IOException {
        if (mode == Mode.TEXT && c == '<') {
            tokenCharacters = 0;
            opening.setLength(0);
            mode = Mode.OPEN;
        }
        if (tokenCharacters == options.maxTokenCharacters()) {
            throw tokenLimit(options.maxTokenCharacters());
        }
        tokenCharacters++;
        if (mode == Mode.OPEN) {
            opening.append(c);
            String prefix = opening.toString();
            if (prefix.equals("<?")) {
                special(Mode.PI);
                return;
            } else if (prefix.equals("<!--")) {
                special(Mode.COMMENT);
                return;
            } else if (prefix.equals("<![CDATA[")) {
                special(Mode.CDATA);
                return;
            } else if (prefix.equals("<!DOCTYPE")) {
                mode = Mode.DECLARATION;
            } else if (!"<!--".startsWith(prefix) && !"<![CDATA[".startsWith(prefix)
                    && !"<!DOCTYPE".startsWith(prefix) && !"<?".startsWith(prefix)) {
                mode = prefix.startsWith("<!") ? Mode.DECLARATION : Mode.TAG;
                markup(c);
            }
        } else if (mode == Mode.TAG || mode == Mode.DECLARATION) {
            markup(c);
        } else if ((mode == Mode.COMMENT && beforePrevious == '-' && previous == '-' && c == '>')
                || (mode == Mode.CDATA && beforePrevious == ']' && previous == ']' && c == '>')
                || (mode == Mode.PI && previous == '?' && c == '>')) {
            endToken();
        }
        beforePrevious = previous;
        previous = c;
    }

    private void markup(char c) throws IOException {
        if (quote != 0) {
            if (c == quote) {
                quote = 0;
            } else if (mode == Mode.TAG) {
                if (attributeCharacters == options.maxAttributeCharacters()) {
                    throw new ResourceLimitException("XML attribute exceeds " + options.maxAttributeCharacters()
                            + " source characters. Increase --xml-max-attribute-characters.");
                }
                attributeCharacters++;
            }
        } else if (c == '\'' || c == '"') {
            quote = c;
            attributeCharacters = 0;
        } else if (c == '>') {
            endToken();
        } else if (mode == Mode.DECLARATION && c == '[') {
            throw new IOException("Internal XML DTD subsets are disabled");
        }
    }

    private void special(Mode next) {
        mode = next;
        // Opening delimiters must not participate in a comment/CDATA/PI closing delimiter.
        previous = 0;
        beforePrevious = 0;
    }

    private void endToken() {
        mode = Mode.TEXT;
        tokenCharacters = 0;
        quote = 0;
    }

    private static ResourceLimitException tokenLimit(int maximum) {
        return new ResourceLimitException("XML token exceeds " + maximum
                + " source characters. Increase --xml-max-token-characters.");
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}
