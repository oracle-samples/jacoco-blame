/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class SourceResolver {
    record Resolution(String path, String reason) {}

    private final Map<String, List<String>> byFilename = new HashMap<>();

    SourceResolver(List<String> files) {
        for (String file : files) {
            String filename = file.substring(file.lastIndexOf('/') + 1);
            byFilename.computeIfAbsent(filename, ignored -> new ArrayList<>()).add(file);
        }
    }

    Resolution resolve(JacocoXmlReader.Source source) {
        String filename = source.path().substring(source.path().lastIndexOf('/') + 1);
        List<String> candidates = byFilename.getOrDefault(filename, List.of()).stream()
                .filter(file -> file.equals(source.path()) || file.endsWith("/" + source.path())).toList();
        if (candidates.isEmpty()) {
            return new Resolution(null, "No tracked file matches the package and source name");
        }
        if (candidates.size() == 1) {
            return new Resolution(candidates.get(0), "");
        }
        int bestScore = -1;
        List<String> best = new ArrayList<>();
        for (String candidate : candidates) {
            String prefix = candidate.substring(0, candidate.length() - source.path().length());
            Set<String> segments = new HashSet<>();
            for (String segment : prefix.split("/")) {
                segments.add(normalize(segment));
            }
            int score = 0;
            for (String group : source.groups()) {
                if (!normalize(group).isEmpty() && segments.contains(normalize(group))) {
                    score++;
                }
            }
            if (score > bestScore) {
                best.clear();
                bestScore = score;
            }
            if (score == bestScore) {
                best.add(candidate);
            }
        }
        return best.size() == 1 ? new Resolution(best.get(0), "")
                : new Resolution(null, "Ambiguous source: " + String.join(", ", best));
    }

    private static String normalize(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }
}
