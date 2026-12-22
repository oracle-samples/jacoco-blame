/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

/** Limits in UTF-16 character units, applied before tokens reach the XML parser. */
public record XmlOptions(int maxTokenCharacters, int maxAttributeCharacters) {
    public XmlOptions {
        if (maxTokenCharacters <= 0 || maxAttributeCharacters <= 0) {
            throw new IllegalArgumentException("XML token and attribute limits must be positive");
        }
    }

    public static XmlOptions defaults() {
        return new XmlOptions(65_536, 4096);
    }
}
