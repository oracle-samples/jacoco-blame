/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Reads source line counters, including nested aggregate-report groups. */
final class JacocoXmlReader {
    private static final int MAX_XML_DEPTH = 128;
    // JaCoCo Report 1.1 vocabulary; validate every start tag before accepting another parser event.
    // A finite vocabulary bounds StAX's document-wide interned symbols, including ignored metadata.
    private static final Map<String, Set<String>> ATTRIBUTES = Map.of(
            "report", Set.of("name"),
            "sessioninfo", Set.of("id", "start", "dump"),
            "group", Set.of("name"),
            "package", Set.of("name"),
            "class", Set.of("name", "sourcefilename"),
            "method", Set.of("name", "desc", "line"),
            "sourcefile", Set.of("name"),
            "line", Set.of("nr", "mi", "ci", "mb", "cb"),
            "counter", Set.of("type", "missed", "covered"));
    private final XmlOptions options;

    JacocoXmlReader() {
        this(XmlOptions.defaults());
    }

    JacocoXmlReader(XmlOptions options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    interface Handler {
        void source(Source source) throws IOException;
        void line(int number, boolean covered) throws IOException;
    }

    record Source(List<String> groups, String path) {
        Source {
            groups = List.copyOf(groups);
        }

        String label() {
            return groups.isEmpty() ? path : String.join(" / ", groups) + " :: " + path;
        }
    }

    void read(Path file, Handler handler) throws IOException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        // JaCoCo's standard external DOCTYPE is accepted but never retrieved.
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, false);
        factory.setProperty("jdk.xml.maxElementDepth", MAX_XML_DEPTH);
        factory.setProperty("jdk.xml.elementAttributeLimit", 64);
        factory.setProperty("jdk.xml.maxXMLNameLimit", 4096);
        factory.setXMLResolver((publicId, systemId, baseUri, namespace) -> {
            throw new XMLStreamException("External XML resources are disabled");
        });
        try (XmlTokenReader input = XmlTokenReader.open(file, options)) {
            try {
                XMLStreamReader reader = factory.createXMLStreamReader(input);
                try {
                    readSources(reader, handler);
                } finally {
                    reader.close();
                }
            } catch (XMLStreamException e) {
                if (input.limitFailure() != null) {
                    throw input.limitFailure();
                }
                throw e;
            }
        } catch (XMLStreamException | IllegalArgumentException e) {
            Throwable cause = e;
            while (cause != null) {
                if (cause instanceof ResourceLimitException limit) {
                    throw limit;
                }
                cause = cause.getCause();
            }
            throw new IOException("Invalid JaCoCo XML: " + e.getMessage(), e);
        }
    }

    private void readSources(XMLStreamReader reader, Handler handler) throws XMLStreamException, IOException {
        List<String> groups = new ArrayList<>();
        List<String> elements = new ArrayList<>();
        String packageName = "";
        boolean reportSeen = false;
        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.ENTITY_REFERENCE) {
                throw new XMLStreamException("XML entity references are disabled");
            }
            if (event == XMLStreamConstants.DTD && reader.getText().contains("[")) {
                throw new XMLStreamException("Internal XML DTD subsets are disabled");
            }
            if (event == XMLStreamConstants.PROCESSING_INSTRUCTION) {
                throw new XMLStreamException("JaCoCo processing instructions are not supported");
            }
            if (event == XMLStreamConstants.START_ELEMENT) {
                validateVocabulary(reader);
                String name = reader.getLocalName();
                String parent = elements.isEmpty() ? "" : elements.get(elements.size() - 1);
                if (elements.isEmpty()) {
                    if (!name.equals("report")) {
                        throw new XMLStreamException("Expected a JaCoCo report root element");
                    }
                    reportSeen = true;
                }
                elements.add(name);
                switch (name) {
                    case "sessioninfo" -> requireParent(parent, "report");
                    case "group" -> {
                        requireParent(parent, "report", "group");
                        groups.add(attribute(reader, "name"));
                    }
                    case "package" -> {
                        requireParent(parent, "report", "group");
                        packageName = attribute(reader, "name");
                        validatePath(packageName, true);
                    }
                    case "sourcefile" -> {
                        requireParent(parent, "package");
                        String filename = attribute(reader, "name");
                        validatePath(filename, false);
                        if (filename.contains("/")) {
                            throw new XMLStreamException("Source name must be a filename");
                        }
                        String sourcePath = packageName.isEmpty() ? filename : packageName + "/" + filename;
                        handler.source(new Source(groups, sourcePath));
                    }
                    case "class" -> requireParent(parent, "package");
                    case "method" -> requireParent(parent, "class");
                    case "counter" -> requireParent(parent, "report", "group", "package", "class", "method", "sourcefile");
                    case "line" -> {
                        requireParent(parent, "sourcefile");
                        int number = nonnegative(reader, "nr");
                        int covered = nonnegative(reader, "ci");
                        int missed = nonnegative(reader, "mi");
                        if (number == 0) {
                            throw new XMLStreamException("Line numbers must be positive");
                        }
                        if (covered > 0 || missed > 0) {
                            handler.line(number, covered > 0);
                        }
                    }
                    default -> { /* The report container has no line-record fields. */ }
                }
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                switch (reader.getLocalName()) {
                    case "group" -> groups.remove(groups.size() - 1);
                    default -> { }
                }
                elements.remove(elements.size() - 1);
            }
        }
        if (!reportSeen) {
            throw new XMLStreamException("Expected a JaCoCo report");
        }
    }

    private static void validateVocabulary(XMLStreamReader reader) throws XMLStreamException {
        if (reader.getNamespaceCount() != 0 || !reader.getName().getNamespaceURI().isEmpty()
                || !reader.getName().getPrefix().isEmpty()) {
            throw new XMLStreamException("JaCoCo XML namespaces are not supported");
        }
        String element = reader.getLocalName();
        Set<String> allowed = ATTRIBUTES.get(element);
        if (allowed == null) {
            throw new XMLStreamException("Unexpected JaCoCo element: " + element);
        }
        for (int i = 0; i < reader.getAttributeCount(); i++) {
            if (!reader.getAttributeName(i).getNamespaceURI().isEmpty()
                    || !reader.getAttributeName(i).getPrefix().isEmpty()
                    || !allowed.contains(reader.getAttributeLocalName(i))) {
                throw new XMLStreamException("Unexpected JaCoCo attribute on " + element + ": "
                        + reader.getAttributeName(i));
            }
        }
    }

    private static void requireParent(String parent, String... allowed) throws XMLStreamException {
        for (String name : allowed) {
            if (parent.equals(name)) {
                return;
            }
        }
        throw new XMLStreamException("Unexpected JaCoCo element nesting under " + parent);
    }

    private String attribute(XMLStreamReader reader, String name) throws XMLStreamException {
        String value = reader.getAttributeValue(null, name);
        if (value == null) {
            throw new XMLStreamException("Missing attribute: " + name);
        }
        if (value.length() > options.maxAttributeCharacters()) {
            throw new XMLStreamException("XML attribute exceeds " + options.maxAttributeCharacters() + " characters: " + name);
        }
        return value;
    }

    private int nonnegative(XMLStreamReader reader, String name) throws XMLStreamException {
        try {
            int number = Integer.parseInt(attribute(reader, name));
            if (number >= 0) {
                return number;
            }
        } catch (NumberFormatException e) {
            throw new XMLStreamException("Invalid integer: " + name, e);
        }
        throw new XMLStreamException("Negative counter: " + name);
    }

    private static void validatePath(String path, boolean allowEmpty) throws XMLStreamException {
        if (allowEmpty && path.isEmpty()) {
            return;
        }
        if (path.contains("\\") || path.indexOf('\0') >= 0) {
            throw new XMLStreamException("Invalid source path");
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new XMLStreamException("Invalid source path component");
            }
        }
    }
}
