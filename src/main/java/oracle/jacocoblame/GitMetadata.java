/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

/** Counts retained paths or commit/author dictionary entries before retaining their strings. */
final class GitMetadata {
    private final GitOptions options;
    private int entries;
    private int characters;

    GitMetadata(GitOptions options) {
        this.options = options;
    }

    void add(String value) throws ResourceLimitException {
        if (entries == options.maxMetadataEntries()) {
            throw new ResourceLimitException("Git metadata entry limit exceeded (" + options.maxMetadataEntries()
                    + "). Increase --git-max-metadata-entries.");
        }
        if (value.length() > options.maxMetadataCharacters() - characters) {
            throw new ResourceLimitException("Git metadata character limit exceeded (" + options.maxMetadataCharacters()
                    + "). Increase --git-max-metadata-characters.");
        }
        entries++;
        characters += value.length();
    }
}
