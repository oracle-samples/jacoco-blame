/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.ByteArrayOutputStream;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import oracle.jacocoblame.ReportData.Totals;

/** Dependency-free tests, executed in Maven's test phase; failed checks always throw. */
public final class ReportTests {
    private static int passed;

    private ReportTests() {}

    public static void main(String[] args) throws Exception {
        sourceResolution();
        xmlParsing();
        gitAttributionAndHtml();
        textconvIsDisabled();
        distinctAuthors();
        failuresAndCli();
        coverageStorage();
        incrementalReports();
        largeReportLowHeap();
        GitTests.run();
        ResourceLimitTests.run();
        System.out.println("Passed " + passed + " checks (including real Git integration)");
    }

    private static void sourceResolution() {
        SourceResolver resolver = new SourceResolver(List.of("module-a/src/main/java/p/A.java",
                "module-b/src/main/java/p/A.java", "src/Default.java", "src/Other.java"));
        JacocoXmlReader.Source source = new JacocoXmlReader.Source(List.of("aggregate", "module-a"), "p/A.java");
        equal("module-a/src/main/java/p/A.java", resolver.resolve(source).path(), "Nested group disambiguation");
        source = new JacocoXmlReader.Source(List.of(), "p/A.java");
        check(resolver.resolve(source).reason().startsWith("Ambiguous"), "Ambiguity reported");
        source = new JacocoXmlReader.Source(List.of(), "Default.java");
        equal("src/Default.java", resolver.resolve(source).path(), "Default package resolution");
        source = new JacocoXmlReader.Source(List.of(), "missing/Other.java");
        check(resolver.resolve(source).path() == null, "Never match filename with wrong package");
    }

    private static void xmlParsing() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-xml-tests-");
        try {
            Path xml = temp.resolve("jacoco.xml");
            String source = "<group name=\"outer\"><group name=\"module-a\"><package name=\"p\">"
                    + "<sourcefile name=\"A.java\">" + line(1, 0, 2) + line(2, 1, 1)
                    + line(2, 0, 4) + line(3, 0, 0) + "</sourcefile></package></group></group>";
            Files.writeString(xml, "<?xml version=\"1.0\"?><!DOCTYPE report PUBLIC \"-//JACOCO//DTD Report 1.1//EN\" "
                    + "\"https://invalid.example.test/report.dtd\"><report name=\"fixture\">" + source + "</report>");
            List<ParsedSource> sources = readXml(xml);
            equal(List.of("outer", "module-a"), sources.get(0).source().groups(), "Nested XML groups");
            equal(Map.of(1, false, 2, true), sources.get(0).lines(), "Partial line, duplicate OR, nonexecutable exclusion");
            for (String invalid : List.of(
                    "<other/>", "<report>",
                    "<report><package name=\"../p\"/></report>",
                    "<report><package name=\"p\"><sourcefile name=\"../A.java\"/></package></report>",
                    "<report><line nr=\"1\" ci=\"0\" mi=\"1\"/></report>",
                    report("A.java", "<line nr=\"zero\" ci=\"1\" mi=\"0\"/>"),
                    report("A.java", line(0, 1, 0)),
                    report("A.java", line(1, -1, 0)),
                    report("A.java", "<line nr=\"1\" mi=\"1\"/>"),
                    "<!DOCTYPE report [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><report>&xxe;</report>",
                    "<!DOCTYPE report [<!ENTITY a \"boom\"><!ENTITY b \"&a;&a;\">]><report>&b;</report>")) {
                Files.writeString(xml, invalid);
                expectIOException(() -> readXml(xml), "Reject malformed or unsafe XML");
            }
            Files.writeString(xml, "<report name=\"empty\"/>");
            equal(List.of(), readXml(xml), "Empty report is valid");
        } finally {
            deleteTree(temp);
        }
    }

    private static void gitAttributionAndHtml() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-git-tests-");
        try {
            Path repo = temp.resolve("repository with spaces");
            Files.createDirectories(repo);
            git(repo, "init", "--quiet");
            Path java = repo.resolve("module-a/src/main/java/p/A.java");
            Files.createDirectories(java.getParent());
            Files.writeString(java, "package p;\nclass A {\n int first = 1;\n int second = 1;\n}\n");
            commit(repo, "Alice Example", "initial");
            String initial = git(repo, "rev-parse", "HEAD").strip();
            Files.writeString(java, "package p;\nclass A {\n int first = 1;\n int second = 2;\n}\n");
            commit(repo, "Bob Example", "modify one line");
            Files.writeString(java, "package p;\nclass A {\n int first = 3;\n int second = 2;\n}\n");
            commit(repo, "aexample@example.test", "alternate author identity");
            Path odd = repo.resolve("src/Odd[1] & <name>.java");
            Files.createDirectories(odd.getParent());
            Files.writeString(odd, "line one\n");
            commit(repo, "Eve & Example", "html encoding");
            // Working-tree edits and untracked lookalikes must not affect commit-based results.
            Files.writeString(java, "dirty\n");
            Files.createDirectories(repo.resolve("untracked/p"));
            Files.writeString(repo.resolve("untracked/p/A.java"), "untracked\n");
            Path xml = temp.resolve("jacoco.xml");
            String coverage = line(2, 1, 0) + line(3, 1, 1) + line(4, 0, 2) + line(5, 0, 1) + line(99, 0, 1);
            Files.writeString(xml, "<report name=\"test\"><group name=\"module-a\"><package name=\"p\">"
                    + "<sourcefile name=\"A.java\">" + coverage + "</sourcefile>"
                    + "<sourcefile name=\"A.java\">" + coverage + "</sourcefile>"
                    + "<sourcefile name=\"Missing.java\">" + line(1, 0, 1) + "</sourcefile></package></group>"
                    + "<package name=\"\"><sourcefile name=\"Odd[1] &amp; &lt;name&gt;.java\">"
                    + line(1, 1, 0) + "</sourcefile></package></report>");
            CoverageReportGenerator generator = new CoverageReportGenerator();
            ReportData result = generator.analyze(xml, repo.resolve("module-a"));
            equal(new Totals(3, 4), result.overall(), "Overall unique line totals");
            equal(new Totals(3, 2), result.assigned(), "Assigned totals");
            equal(new Totals(0, 2), result.unresolved(), "Missing file and missing line totals");
            equal(result.overall(), result.assigned().plus(result.unresolved()), "All counters reconcile");
            equal(2, result.resolvedFiles().size(), "Resolved source count");
            equal(2, result.unresolvedCoverage().size(), "Unresolved entries");
            ReportData.Author alice = result.authors().stream().filter(a -> a.name().equals("Alice Example")).findFirst().orElseThrow();
            equal(new Totals(1, 1), alice.totals(), "Exact author totals");
            equal(1, alice.files().size(), "Unique file count across multiple lines");
            ReportData.Author alias = result.authors().stream().filter(a -> a.name().equals("aexample@example.test"))
                    .findFirst().orElseThrow();
            equal(new Totals(1, 0), alias.totals(), "Similar username remains separate and unchanged");
            equal(4, result.authors().size(), "No author consolidation");
            equal("Alice Example", result.authors().get(0).name(), "Missed descending, author tie break");
            equal("Bob Example", result.authors().get(1).name(), "Default missed ordering");
            ReportData historical = generator.analyze(xml, repo, initial);
            check(historical.authors().stream().noneMatch(a -> a.name().equals("Bob Example")), "Historical revision attribution");
            equal(initial, historical.revision(), "Report records exact commit");
            Path output = temp.resolve("output/report.html");
            generator.generate(xml, repo, output);
            String html = Files.readString(output);
            check(html.contains("based on <code>git blame</code> (user who last edited each line)"), "Required subtitle");
            check(html.contains("data-default-sort-column=\"2\" data-default-sort-direction=\"desc\""), "Default author sort");
            check(html.contains("<details id=\"resolved-files-section\"><summary>"), "Resolved starts collapsed");
            check(html.contains("<details id=\"unresolved-coverage-section\"><summary>"), "Unresolved starts collapsed");
            check(html.contains("overflow-x: auto"), "Horizontal scrolling");
            check(html.contains("Eve &amp; Example"), "Author HTML encoding");
            ReportData malicious = new ReportData(result.xml(), result.repository(), result.revision(), result.overall(),
                    result.assigned(), result.unresolved(), List.of(new ReportData.Author("<script>alert(1)</script>",
                    new Totals(1, 0), Set.of("source"))), result.resolvedFiles(), result.unresolvedCoverage());
            String encoded = new HtmlReportWriter().render(malicious);
            check(encoded.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), "Escape tags in public model");
            check(!encoded.contains("<script>alert(1)</script>"), "No executable author content");
            check(html.contains("Odd[1] &amp; &lt;name&gt;.java"), "Literal special-character filename and escaping");
            equal(20, html.split("<button ", -1).length - 1, "Every table column has a sort button");
            expectIOException(() -> new HtmlReportWriter().write(result, xml), "Protect XML input from overwrite");
            // Replace a preexisting report and verify the public model's collections are immutable.
            new HtmlReportWriter().write(result, output);
            equal(html, Files.readString(output), "Deterministic atomic replacement");
            try {
                result.authors().clear();
                throw new AssertionError("Report authors must be immutable");
            } catch (UnsupportedOperationException expected) {
                passed++;
            }
            ByteArrayOutputStream messages = new ByteArrayOutputStream();
            try (PrintStream stream = new PrintStream(messages, true, StandardCharsets.UTF_8)) {
                equal(0, Main.run(new String[]{xml.toString(), repo.toString(), "--output", output.toString(),
                        "--revision", initial}, stream, stream), "CLI success");
            }
            check(messages.toString(StandardCharsets.UTF_8).contains("unresolved lines"), "CLI exposes unresolved count");
        } finally {
            deleteTree(temp);
        }
    }

    private static void textconvIsDisabled() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-textconv-tests-");
        try {
            git(temp, "init", "--quiet");
            Files.createDirectories(temp.resolve("p"));
            Files.writeString(temp.resolve("p/A.java"), "class A {\n}\n");
            Files.writeString(temp.resolve(".gitattributes"), "*.java diff=audit\n");
            commit(temp, "Test User", "textconv fixture");
            // Git appends the source filename as the value, recording helper execution locally.
            git(temp, "config", "diff.audit.textconv", "git config --local audit.textconv-invoked");
            git(temp, "config", "audit.textconv-invoked", "false");
            git(temp, "blame", "--textconv", "HEAD", "--", "p/A.java");
            check(!git(temp, "config", "--get", "audit.textconv-invoked").strip().equals("false"),
                    "Fixture textconv helper executes when enabled");
            git(temp, "config", "audit.textconv-invoked", "false");

            Path xml = temp.resolve("jacoco.xml");
            Files.writeString(xml, report("A.java", line(1, 1, 0) + line(2, 0, 1)));
            ReportData result = new CoverageReportGenerator().analyze(xml, temp);
            equal("false", git(temp, "config", "--get", "audit.textconv-invoked").strip(),
                    "Report generation must not execute textconv helpers");
            equal(new Totals(1, 1), result.assigned(), "Attribute raw committed source lines");
            equal(new Totals(0, 0), result.unresolved(), "Raw source lines remain resolved");
        } finally {
            deleteTree(temp);
        }
    }

    private static void failuresAndCli() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-failures-");
        try {
            Path xml = temp.resolve("jacoco.xml");
            Files.writeString(xml, "<report/>");
            CoverageReportGenerator generator = new CoverageReportGenerator();
            expectIOException(() -> generator.analyze(xml, temp), "Non-Git directory");
            git(temp, "init", "--quiet");
            expectIOException(() -> generator.analyze(xml, temp), "Repository without commits");
            Files.writeString(temp.resolve("README"), "fixture");
            commit(temp, "Test User", "initial");
            equal(new Totals(0, 0), generator.analyze(xml, temp).overall(), "Empty report generation");
            expectIOException(() -> generator.analyze(xml, temp, "--help"), "Revision option injection rejected");
            expectIOException(() -> generator.analyze(temp.resolve("missing.xml"), temp), "Missing XML");
            try (PrintStream stream = new PrintStream(new ByteArrayOutputStream())) {
                equal(0, Main.run(new String[]{"--help"}, stream, stream), "CLI help");
                equal(2, Main.run(new String[]{}, stream, stream), "CLI missing arguments");
                equal(2, Main.run(new String[]{"a", "b", "--unknown", "x"}, stream, stream), "CLI unknown option");
                equal(2, Main.run(new String[]{"a", "b", "-o"}, stream, stream), "CLI missing option value");
                equal(1, Main.run(new String[]{"missing.xml", temp.toString()}, stream, stream), "CLI I/O failure");
            }
        } finally {
            deleteTree(temp);
        }
    }

    private static void distinctAuthors() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-distinct-authors-");
        try {
            git(temp, "init", "--quiet");
            List<String> names = List.of("Alice Example", "ALICE EXAMPLE", "alice_example", "alice.example",
                    "Alice B Example", "aexample", "aexample@example.test");
            StringBuilder xml = new StringBuilder("<report><package name=\"\">");
            for (int i = 0; i < names.size(); i++) {
                String file = "Source" + i + ".java";
                Files.writeString(temp.resolve(file), "line\n");
                commit(temp, names.get(i), "author " + i);
                xml.append("<sourcefile name=\"").append(file).append("\">")
                        .append(line(1, 1, 0)).append("</sourcefile>");
            }
            xml.append("</package></report>");
            Path input = temp.resolve("jacoco.xml");
            Files.writeString(input, xml);
            ReportData report = new CoverageReportGenerator().analyze(input, temp);
            equal(Set.copyOf(names), report.authors().stream().map(ReportData.Author::name)
                    .collect(java.util.stream.Collectors.toSet()), "Preserve all distinct Git names verbatim");
            for (ReportData.Author author : report.authors()) {
                equal(new Totals(1, 0), author.totals(), "Independent totals for " + author.name());
                equal(1, author.files().size(), "Independent file count for " + author.name());
            }
        } finally {
            deleteTree(temp);
        }
    }

    private static void coverageStorage() throws Exception {
        check(!CoverageOptions.defaults().diskSpillEnabled(), "Disk spill defaults to off");
        check(CoverageOptions.defaults().spillDirectory() == null, "Default spill parent uses JVM temp directory");
        Path temp = Files.createTempDirectory("jacoco-store-tests-");
        try {
            try (SortedRecordStore store = new SortedRecordStore(new CoverageOptions(2, false,
                    temp.resolve("unused"), 1024))) {
                store.add(0, 1, false);
                store.add(0, Integer.MAX_VALUE, false);
                store.add(0, 1, true);
                expectIOException(() -> store.add(1, 1, true), "Reject coverage beyond memory-only capacity");
                try (SortedRecordStore.Cursor cursor = store.sorted()) {
                    check(cursor.next() && SortedRecordStore.flag(cursor.value()), "Merge duplicate at full capacity");
                    check(cursor.next(), "Retain second unique record");
                    equal(Integer.MAX_VALUE, SortedRecordStore.number(cursor.value()), "Preserve maximum line number");
                    check(!cursor.next(), "Memory cursor ends after unique records");
                }
            }
            check(!Files.exists(temp.resolve("unused")), "Memory-only mode does not create storage");
            Map<Long, Boolean> expected = new TreeMap<>();
            try (SortedRecordStore store = new SortedRecordStore(new CoverageOptions(3, true, temp, 1_000_000))) {
                for (int pass = 0; pass < 2; pass++) {
                    for (int source = 2; source >= 0; source--) {
                        for (int line = 60; line > 0; line--) {
                            boolean covered = pass == 1 && line % 3 == 0;
                            store.add(source, line, covered);
                            long key = ((long) source << 32) | line;
                            expected.merge(key, covered, (a, b) -> a || b);
                        }
                    }
                }
                try (var paths = Files.list(temp)) {
                    check(paths.findAny().isPresent(), "Enabled spill creates private temporary storage");
                }
                try (SortedRecordStore.Cursor cursor = store.sorted()) {
                    for (var entry : expected.entrySet()) {
                        check(cursor.next(), "Spill merge retains each unique record");
                        long record = cursor.value();
                        equal(entry.getKey(), ((long) SortedRecordStore.key(record) << 32)
                                | SortedRecordStore.number(record), "External sort ordering");
                        equal(entry.getValue(), SortedRecordStore.flag(record), "OR coverage across spill runs");
                    }
                    check(!cursor.next(), "External merge removes duplicate records");
                }
            }
            assertEmptyDirectory(temp, "Successful spill removes all temporary storage");
            try (SortedRecordStore store = new SortedRecordStore(new CoverageOptions(2, true, temp, 40))) {
                for (int i = 1; i <= 4; i++) {
                    store.add(0, i, true);
                }
                expectIOException(store::sorted, "Enforce quota including simultaneous merge inputs and output");
            }
            assertEmptyDirectory(temp, "Quota failure removes partial spill files");
            try (SortedRecordStore store = new SortedRecordStore(new CoverageOptions(1, true, null, 1024))) {
                store.add(0, 1, false);
                store.add(0, 2, true);
                try (SortedRecordStore.Cursor cursor = store.sorted()) {
                    check(cursor.next() && cursor.next() && !cursor.next(), "Spill works with default JVM temp parent");
                }
            }
            for (CoverageOptions options : List.of(new CoverageOptions(1, false, null, 1),
                    new CoverageOptions(1, true, null, 1))) {
                equal(1, options.maxBufferedRecords(), "Small positive buffer is configurable");
            }
            expectIllegalArgument(() -> new CoverageOptions(0, false, null, 1024), "Reject zero buffer");
            expectIllegalArgument(() -> new CoverageOptions(1, true, null, 0), "Reject zero disk quota");
        } finally {
            deleteTree(temp);
        }
    }

    private static void incrementalReports() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-incremental-tests-");
        try {
            Path repo = temp.resolve("repository");
            Files.createDirectories(repo.resolve("p"));
            git(repo, "init", "--quiet");
            Files.writeString(repo.resolve("p/A.java"), "class A {\n int value;\n}\n");
            Files.writeString(repo.resolve("p/B.java"), "class B {}\n");
            commit(repo, "Test User", "streaming fixture");
            String missing = "<sourcefile name=\"Missing.java\">" + line(10, 0, 1) + line(11, 1, 0) + "</sourcefile>";
            Path xml = temp.resolve("jacoco.xml");
            Files.writeString(xml, "<report><group name=\"first\"><package name=\"p\">"
                    + "<sourcefile name=\"A.java\">" + line(3, 0, 1) + line(1, 0, 1) + line(2, 1, 0)
                    + "</sourcefile>" + missing + "<sourcefile name=\"B.java\">" + line(1, 1, 0)
                    + "</sourcefile></package></group><group name=\"second\"><package name=\"p\">"
                    + "<sourcefile name=\"A.java\">" + line(1, 1, 0) + line(99, 0, 1)
                    + "</sourcefile></package></group><group name=\"first\"><package name=\"p\">"
                    + "<sourcefile name=\"Missing.java\">" + line(11, 1, 0) + line(10, 0, 1) + line(10, 0, 1)
                    + "</sourcefile><sourcefile name=\"Missing.java\">" + line(12, 0, 1)
                    + "</sourcefile></package></group><group name=\"empty\"><package name=\"p\">"
                    + "<sourcefile name=\"A.java\"/></package></group></report>");
            ReportData memory = new CoverageReportGenerator().analyze(xml, repo);
            equal(new Totals(4, 4), memory.overall(), "Merge non-adjacent sources and deduplicate unresolved records");
            equal(new Totals(3, 1), memory.assigned(), "Streamed author attribution");
            equal(3, memory.unresolvedCoverage().size(), "Keep distinct unresolved records with the same source label");
            equal("first :: p/A.java; second :: p/A.java", memory.resolvedFiles().get(0).source(),
                    "Empty source occurrences do not add labels");
            equal(memory, new CoverageReportGenerator(new CoverageOptions(100, true,
                    temp.resolve("not-created"), 1024)).analyze(xml, repo), "Small reports need no disk even when enabled");
            check(!Files.exists(temp.resolve("not-created")), "Spill directory is created lazily");
            Path spill = temp.resolve("spill with spaces");
            Files.createDirectories(spill);
            CoverageReportGenerator spilling = new CoverageReportGenerator(new CoverageOptions(2, true, spill, 1_000_000));
            ReportData disk = spilling.analyze(xml, repo);
            equal(memory, disk, "Memory and disk modes produce identical report data");
            equal(new HtmlReportWriter().render(memory), new HtmlReportWriter().render(disk), "Both modes render identical HTML");
            assertEmptyDirectory(spill, "Analysis cleans spill storage");
            Path output = temp.resolve("report.html");
            Files.writeString(output, "existing report");
            expectIOException(() -> new CoverageReportGenerator(new CoverageOptions(2, false, spill, 1024))
                    .generate(xml, repo, output), "Disabled spill reports buffer exhaustion");
            equal("existing report", Files.readString(output), "Buffer failure leaves existing output intact");
            Files.writeString(xml, report("A.java", line(1, 1, 0) + line(2, 1, 0) + line(3, 1, 0)) + "<broken>");
            expectIOException(() -> spilling.analyze(xml, repo), "Malformed XML after spill fails safely");
            assertEmptyDirectory(spill, "Malformed XML removes spill files");
            Files.writeString(xml, "<report>" + "<group name=\"g\">".repeat(130)
                    + "</group>".repeat(130) + "</report>");
            expectIOException(() -> readXml(xml), "Bound XML nesting depth");
            Files.writeString(xml, "<report><group name=\"" + "x".repeat(4097) + "\"/></report>");
            expectIOException(() -> readXml(xml), "Bound retained attribute lengths");
            Files.writeString(xml, report("A.java", line(1, 1, 0) + line(2, 0, 1) + line(3, 1, 0)));
            try (PrintStream stream = new PrintStream(new ByteArrayOutputStream())) {
                equal(0, Main.run(new String[]{xml.toString(), repo.toString(), "--disk-spill", "--buffer-records", "2",
                        "--spill-directory", spill.toString(), "--max-spill-bytes", "1024", "--output", output.toString()},
                        stream, stream), "CLI accepts spill configuration");
                equal(1, Main.run(new String[]{xml.toString(), repo.toString(), "--buffer-records", "2"},
                        stream, stream), "CLI defaults spill to off");
                for (String value : List.of("0", "-1", "not-a-number")) {
                    equal(2, Main.run(new String[]{xml.toString(), repo.toString(), "--buffer-records", value},
                            stream, stream), "CLI rejects invalid buffer setting");
                }
                equal(2, Main.run(new String[]{xml.toString(), repo.toString(), "--max-spill-bytes", "0"},
                        stream, stream), "CLI rejects invalid disk quota");
            }
            assertEmptyDirectory(spill, "CLI cleans spill storage");
        } finally {
            deleteTree(temp);
        }
    }

    private static void largeReportLowHeap() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-low-heap-tests-");
        try {
            Path repo = temp.resolve("repository");
            Files.createDirectories(repo.resolve("p"));
            git(repo, "init", "--quiet");
            Files.writeString(repo.resolve("p/A.java"), "class A {}\n");
            commit(repo, "Test User", "large report fixture");
            Path xml = temp.resolve("large.xml");
            try (BufferedWriter writer = Files.newBufferedWriter(xml)) {
                writer.write("<report><package name=\"p\"><sourcefile name=\"A.java\">");
                for (int i = 1; i <= 1_000_000; i++) {
                    writer.write(line(i, 1, 0));
                }
                writer.write("</sourcefile></package></report>");
            }
            Path jvmTemp = temp.resolve("jvm-temp");
            Files.createDirectories(jvmTemp);
            for (boolean spill : List.of(false, true)) {
                List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-Xmx32m", "-Djava.io.tmpdir=" + jvmTemp, "-cp", System.getProperty("java.class.path"),
                        Main.class.getName(), xml.toString(), repo.toString(), "--output", temp.resolve("report.html").toString()));
                if (spill) {
                    command.add("--disk-spill");
                }
                Path log = temp.resolve("child.log");
                Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
                try {
                    process.getOutputStream().close();
                    check(process.waitFor(60, TimeUnit.SECONDS), "Large report finishes within bounded time");
                    String message = Files.readString(log);
                    check(!message.contains("OutOfMemoryError"), "Large XML does not exhaust a 32 MiB heap");
                    equal(spill ? 0 : 1, process.exitValue(), "Low-heap result matches spill setting: " + message);
                    check(message.contains(spill ? "1 attributed lines, 999999 unresolved lines" : "Enable --disk-spill"),
                            "Low-heap run reports exact totals or actionable buffer limit");
                } finally {
                    if (process.isAlive()) {
                        process.destroyForcibly().waitFor();
                    }
                }
                assertEmptyDirectory(jvmTemp, "Default java.io.tmpdir storage is cleaned after child run");
            }
        } finally {
            deleteTree(temp);
        }
    }

    static void assertEmptyDirectory(Path directory, String message) throws IOException {
        try (var paths = Files.list(directory)) {
            check(paths.findAny().isEmpty(), message);
        }
    }

    static void expectIllegalArgument(ThrowingAction action, String message) throws Exception {
        try {
            action.run();
            throw new AssertionError(message + ": expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            check(!expected.getMessage().isBlank(), message + " has diagnostic");
        }
    }

    static String report(String filename, String lines) {
        return "<report><package name=\"p\"><sourcefile name=\"" + filename + "\">" + lines
                + "</sourcefile></package></report>";
    }

    private record ParsedSource(JacocoXmlReader.Source source, Map<Integer, Boolean> lines) {}

    private static List<ParsedSource> readXml(Path xml) throws IOException {
        List<ParsedSource> sources = new ArrayList<>();
        new JacocoXmlReader().read(xml, new JacocoXmlReader.Handler() {
            @Override
            public void source(JacocoXmlReader.Source source) {
                sources.add(new ParsedSource(source, new TreeMap<>()));
            }

            @Override
            public void line(int number, boolean covered) {
                sources.get(sources.size() - 1).lines().merge(number, covered, (a, b) -> a || b);
            }
        });
        return sources;
    }

    static String line(int number, int covered, int missed) {
        return "<line nr=\"" + number + "\" ci=\"" + covered + "\" mi=\"" + missed + "\" mb=\"0\" cb=\"0\"/>";
    }

    static void commit(Path repo, String author, String message) throws Exception {
        git(repo, "add", "--all");
        git(repo, "-c", "user.name=" + author, "-c", "user.email=test@example.test", "-c",
                "core.hooksPath=" + repo.resolve("no-hooks"), "-c", "commit.gpgsign=false", "commit", "--quiet", "-m", message);
    }

    static String git(Path repo, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(List.of(args));
        Path output = Files.createTempFile("jacoco-test-git-", ".log");
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
            builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
            builder.environment().put("GIT_CONFIG_GLOBAL", repo.resolve("absent-gitconfig").toString());
            process = builder.start();
            process.getOutputStream().close();
            check(process.waitFor(20, TimeUnit.SECONDS), "Test Git command completed");
            String text = Files.readString(output);
            if (process.exitValue() != 0) {
                throw new IOException("Test Git command failed: " + text);
            }
            return text;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            Files.deleteIfExists(output);
        }
    }

    static void deleteTree(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
        passed++;
    }

    static void equal(Object expected, Object actual, String message) {
        check(expected.equals(actual), message + ": expected " + expected + ", got " + actual);
    }

    static void expectIOException(ThrowingAction action, String message) throws Exception {
        try {
            action.run();
            throw new AssertionError(message + ": expected IOException");
        } catch (IOException expected) {
            check(!expected.getMessage().isBlank(), message + " has diagnostic");
        }
    }

    @FunctionalInterface
    interface ThrowingAction {
        void run() throws Exception;
    }
}
