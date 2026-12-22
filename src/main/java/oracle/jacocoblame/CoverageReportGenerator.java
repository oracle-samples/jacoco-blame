/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import oracle.jacocoblame.ReportData.Author;
import oracle.jacocoblame.ReportData.ResolvedFile;
import oracle.jacocoblame.ReportData.Totals;
import oracle.jacocoblame.ReportData.UnresolvedCoverage;

/** Public library entry point for CLI, Maven, Ant, or other Java callers. No global mutable state. */
public final class CoverageReportGenerator {
    private final CoverageOptions options;
    private final GitOptions gitOptions;
    private final XmlOptions xmlOptions;
    private final ReportOptions reportOptions;

    public CoverageReportGenerator() {
        this(CoverageOptions.defaults());
    }

    public CoverageReportGenerator(CoverageOptions options) {
        this(options, GitOptions.defaults());
    }

    public CoverageReportGenerator(CoverageOptions options, GitOptions gitOptions) {
        this(options, gitOptions, XmlOptions.defaults(), ReportOptions.defaults());
    }

    public CoverageReportGenerator(CoverageOptions options, GitOptions gitOptions,
                                   XmlOptions xmlOptions, ReportOptions reportOptions) {
        this.options = Objects.requireNonNull(options, "options");
        this.gitOptions = Objects.requireNonNull(gitOptions, "gitOptions");
        this.xmlOptions = Objects.requireNonNull(xmlOptions, "xmlOptions");
        this.reportOptions = Objects.requireNonNull(reportOptions, "reportOptions");
    }

    /** Analyze coverage against HEAD. The working tree need not be clean. */
    public ReportData analyze(Path jacocoXml, Path gitRepository) throws IOException {
        return analyze(jacocoXml, gitRepository, "HEAD");
    }

    /**
     * Analyze coverage against a commit-ish, resolved once to an immutable commit ID.
     * The XML must describe sources from that commit; line numbers cannot establish version equivalence.
     * Missing sources, ambiguous matches and unmatched line numbers are included as unresolved coverage.
     */
    public ReportData analyze(Path jacocoXml, Path gitRepository, String revision) throws IOException {
        Objects.requireNonNull(jacocoXml, "jacocoXml");
        Objects.requireNonNull(gitRepository, "gitRepository");
        Objects.requireNonNull(revision, "revision");
        if (revision.isBlank()) {
            throw new IllegalArgumentException("Revision must not be blank");
        }
        SpillBudget budget = new SpillBudget(options.maxSpillBytes());
        GitRepository git = new GitRepository(gitRepository, revision, gitOptions, options, budget);
        ReportBudget reportBudget = new ReportBudget(reportOptions);
        reportBudget.text(jacocoXml.toAbsolutePath().normalize().toString());
        reportBudget.text(git.root().toString());
        reportBudget.text(git.revision());
        try (SortedRecordStore records = new SortedRecordStore(options, budget)) {
            SourceIndex index = new SourceIndex(new SourceResolver(git.files()), records, reportBudget);
            new JacocoXmlReader(xmlOptions).read(jacocoXml, index);
            try (SortedRecordStore.Cursor cursor = records.sorted()) {
                return summarize(jacocoXml, git, index.files, cursor, reportBudget);
            }
        }
    }

    private static ReportData summarize(Path jacocoXml, GitRepository git, List<FileCoverage> files,
                                        SortedRecordStore.Cursor cursor, ReportBudget budget) throws IOException {
        Totals overall = new Totals(0, 0);
        Map<String, AuthorCoverage> rawAuthors = new TreeMap<>();
        List<UnresolvedCoverage> unresolved = new ArrayList<>();
        List<ResolvedFile> resolved = new ArrayList<>();
        Set<UnresolvedIdentity> seenUnresolved = new HashSet<>();
        boolean hasRecord = cursor.next();
        while (hasRecord) {
            int id = SortedRecordStore.key(cursor.value());
            FileCoverage file = files.get(id);
            String path = file.path;
            long labelCharacters = 2L * Math.max(0, file.labels.size() - 1);
            for (String text : file.labels) {
                labelCharacters += text.length();
            }
            budget.characters(labelCharacters);
            String label = String.join("; ", file.labels);
            String failure = file.reason;
            BlameRanges blame = null;
            if (path != null) {
                try {
                    blame = git.blame(path);
                } catch (ResourceLimitException e) {
                    throw e;
                } catch (IOException e) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw e;
                    }
                    failure = e.getMessage();
                }
            }
            try (BlameRanges attribution = blame) {
                MessageDigest digest = path == null ? fingerprint() : null;
                ByteBuffer encoded = ByteBuffer.allocate(Integer.BYTES);
                long covered = 0;
                long missed = 0;
                long unmatchedCovered = 0;
                long unmatchedMissed = 0;
                do {
                    long record = cursor.value();
                    boolean isCovered = SortedRecordStore.flag(record);
                    if (isCovered) {
                        covered++;
                    } else {
                        missed++;
                    }
                    if (digest != null) {
                        // Fingerprint canonical, deduplicated line data independently of its source ID.
                        encoded.clear();
                        encoded.putInt((int) record);
                        digest.update(encoded.array());
                    }
                    String author = attribution == null ? null : attribution.authorAt(SortedRecordStore.number(record));
                    if (author == null) {
                        if (isCovered) {
                            unmatchedCovered++;
                        } else {
                            unmatchedMissed++;
                        }
                    } else {
                        AuthorCoverage summary = rawAuthors.get(author);
                        if (summary == null) {
                            budget.row(author);
                            summary = new AuthorCoverage();
                            rawAuthors.put(author, summary);
                        }
                        summary.add(isCovered);
                        if (!summary.files.contains(path)) {
                            budget.membership();
                            summary.files.add(path);
                        }
                    }
                    hasRecord = cursor.next();
                } while (hasRecord && SortedRecordStore.key(cursor.value()) == id);
                if (attribution != null) {
                    attribution.drain();
                }
                Totals fileTotals = new Totals(covered, missed);
                if (digest != null) {
                    UnresolvedIdentity identity = new UnresolvedIdentity(file.source,
                            HexFormat.of().formatHex(digest.digest()));
                    if (seenUnresolved.contains(identity)) {
                        continue;
                    }
                    budget.text(identity.fingerprint());
                    seenUnresolved.add(identity);
                }
                overall = overall.plus(fileTotals);
                if (failure != null) {
                    budget.row(label, path == null ? "" : path, failure);
                    unresolved.add(new UnresolvedCoverage(label, path == null ? "" : path, failure, fileTotals));
                    continue;
                }
                Totals unmatched = new Totals(unmatchedCovered, unmatchedMissed);
                budget.row(label, path);
                resolved.add(new ResolvedFile(label, path, fileTotals, fileTotals.total() - unmatched.total()));
                if (unmatched.total() != 0) {
                    String reason = "Coverage line numbers absent from the selected commit (possible source/report mismatch)";
                    budget.row(label, path, reason);
                    unresolved.add(new UnresolvedCoverage(label, path,
                            reason, unmatched));
                }
            }
        }
        List<Author> authors = new ArrayList<>();
        Totals assigned = new Totals(0, 0);
        for (Map.Entry<String, AuthorCoverage> entry : rawAuthors.entrySet()) {
            AuthorCoverage summary = entry.getValue();
            Totals totals = new Totals(summary.covered, summary.missed);
            authors.add(new Author(entry.getKey(), totals, summary.files));
            assigned = assigned.plus(totals);
        }
        authors.sort(Comparator.comparingLong((Author author) -> author.totals().missed()).reversed()
                .thenComparing(Author::name));
        unresolved.sort(Comparator.comparing(UnresolvedCoverage::source).thenComparing(UnresolvedCoverage::reason));
        resolved.sort(Comparator.comparing(ResolvedFile::repositoryFile));
        Totals unresolvedTotals = unresolved.stream().map(UnresolvedCoverage::totals)
                .reduce(new Totals(0, 0), Totals::plus);
        return new ReportData(jacocoXml.toAbsolutePath().normalize(), git.root(), git.revision(), overall,
                assigned, unresolvedTotals, authors, resolved, unresolved);
    }

    /** Analyze HEAD and write a self-contained UTF-8 HTML report, replacing an existing output file. */
    public ReportData generate(Path jacocoXml, Path gitRepository, Path output) throws IOException {
        ReportData report = analyze(jacocoXml, gitRepository);
        new HtmlReportWriter(reportOptions).write(report, output);
        return report;
    }

    private static MessageDigest fingerprint() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable for unresolved coverage deduplication", e);
        }
    }

    private record UnresolvedIdentity(JacocoXmlReader.Source source, String fingerprint) {}

    private static final class FileCoverage {
        private final String path;
        private final JacocoXmlReader.Source source;
        private final String reason;
        private final Set<String> labels = new TreeSet<>();

        FileCoverage(String path, JacocoXmlReader.Source source, String reason) {
            this.path = path;
            this.source = source;
            this.reason = reason;
        }
    }

    private static final class SourceIndex implements JacocoXmlReader.Handler {
        private final SourceResolver resolver;
        private final SortedRecordStore records;
        private final ReportBudget budget;
        private final List<FileCoverage> files = new ArrayList<>();
        private final Map<String, Integer> resolvedIds = new HashMap<>();
        private JacocoXmlReader.Source current;
        private int currentId = -1;

        SourceIndex(SourceResolver resolver, SortedRecordStore records, ReportBudget budget) {
            this.resolver = resolver;
            this.records = records;
            this.budget = budget;
        }

        @Override
        public void source(JacocoXmlReader.Source source) {
            current = source;
            currentId = -1;
        }

        @Override
        public void line(int number, boolean covered) throws IOException {
            if (currentId < 0) {
                SourceResolver.Resolution resolution = resolver.resolve(current);
                Integer existing = resolution.path() == null ? null : resolvedIds.get(resolution.path());
                if (existing == null) {
                    budget.source();
                    budget.characters((resolution.path() == null ? 0L : resolution.path().length())
                            + resolution.reason().length());
                    if (resolution.path() == null) {
                        budget.text(current.path());
                        for (String group : current.groups()) {
                            budget.text(group);
                        }
                    }
                    currentId = files.size();
                    files.add(new FileCoverage(resolution.path(), resolution.path() == null ? current : null,
                            resolution.reason().isEmpty()
                            ? null : resolution.reason()));
                    if (resolution.path() != null) {
                        resolvedIds.put(resolution.path(), currentId);
                    }
                } else {
                    currentId = existing;
                }
                String label = current.label();
                if (!files.get(currentId).labels.contains(label)) {
                    budget.text(label);
                    files.get(currentId).labels.add(label);
                }
            }
            records.add(currentId, number, covered);
        }

    }

    private static final class AuthorCoverage {
        private long covered;
        private long missed;
        private final Set<String> files = new TreeSet<>();

        void add(boolean isCovered) {
            if (isCovered) {
                covered++;
            } else {
                missed++;
            }
        }
    }
}
