/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import static oracle.jacocoblame.ReportTests.check;
import static oracle.jacocoblame.ReportTests.commit;
import static oracle.jacocoblame.ReportTests.deleteTree;
import static oracle.jacocoblame.ReportTests.equal;
import static oracle.jacocoblame.ReportTests.expectIOException;
import static oracle.jacocoblame.ReportTests.expectIllegalArgument;
import static oracle.jacocoblame.ReportTests.git;
import static oracle.jacocoblame.ReportTests.line;
import static oracle.jacocoblame.ReportTests.report;
import static oracle.jacocoblame.ReportTests.ThrowingAction;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Runtime-generated allocation-boundary regressions; no large fixtures are checked into Git. */
final class ResourceLimitTests {
    private ResourceLimitTests() {}

    static void run() throws Exception {
        xmlLimits();
        xmlVocabulary();
        rendering();
        analysisBudgets();
        lowHeapRegressions();
    }

    private static void expectLimit(ThrowingAction action, String part) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected resource limit: " + part);
        } catch (ResourceLimitException expected) {
            check(expected.getMessage().contains(part), "Actionable allocation limit: " + expected.getMessage());
        }
    }

    private static void readXml(Path path, XmlOptions options) throws IOException {
        new JacocoXmlReader(options).read(path, new JacocoXmlReader.Handler() {
            @Override public void source(JacocoXmlReader.Source source) {}
            @Override public void line(int number, boolean covered) {}
        });
    }

    private static void xmlLimits() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-xml-boundary-tests-");
        try {
            Path xml = temp.resolve("input.xml");
            for (String valid : List.of("<report/>", "<report name='>>>>>>>>'/>",
                    "<report><!-- < > ' \" --><![CDATA[< > ' \" ]]></report>")) {
                Files.writeString(xml, valid);
                readXml(xml, new XmlOptions(128, 8));
                // One character per read verifies delimiter/quote state across every boundary.
                StringReader chunks = new StringReader(valid) {
                    @Override public int read(char[] buffer, int offset, int length) throws IOException {
                        return super.read(buffer, offset, Math.min(length, 1));
                    }
                };
                try (Reader guard = new XmlTokenReader(chunks, new XmlOptions(128, 8))) {
                    StringWriter copy = new StringWriter();
                    guard.transferTo(copy);
                    equal(valid, copy.toString(), "Lexical guard preserves content across split delimiters");
                }
            }
            try (Reader guard = new XmlTokenReader(new StringReader("<?work < > ' \" ?>"), new XmlOptions(128, 8))) {
                StringWriter copy = new StringWriter();
                guard.transferTo(copy);
                equal("<?work < > ' \" ?>", copy.toString(), "Size guard preserves PI syntax; vocabulary validation rejects it");
            }
            Files.writeString(xml, "<report/>");
            readXml(xml, new XmlOptions(9, 8));
            expectLimit(() -> readXml(xml, new XmlOptions(8, 8)), "token exceeds");
            for (String excessive : List.of("<report ignored='" + ">".repeat(9) + "'/>",
                    "<report ignored=\"" + "&amp;".repeat(3) + "\"/>")) {
                Files.writeString(xml, excessive);
                expectLimit(() -> readXml(xml, new XmlOptions(256, 8)), "attribute exceeds");
            }
            for (String excessive : List.of("<report><!--" + "> < ' \"".repeat(20) + "--></report>",
                    "<report><![CDATA[" + "> < ' \"".repeat(20) + "]]></report>",
                    "<report><?work " + "> < ' \"".repeat(20) + "?></report>",
                    "<report>" + "x".repeat(100) + "</report>",
                    "<report a0='x' a1='x' a2='x' a3='x' a4='x' a5='x'/>")) {
                Files.writeString(xml, excessive);
                expectLimit(() -> readXml(xml, new XmlOptions(32, 16)), "token exceeds");
            }
            Files.writeString(xml, "<report><group name='" + "x".repeat(5000) + "'/></report>");
            expectLimit(() -> readXml(xml, XmlOptions.defaults()), "attribute exceeds");
            readXml(xml, new XmlOptions(65_536, 6000));
            check(true, "Configured attribute limit permits values above the default");
            Files.writeString(xml, "<report><!--" + "x".repeat(70_000) + "--></report>");
            expectLimit(() -> readXml(xml, XmlOptions.defaults()), "token exceeds");
            readXml(xml, new XmlOptions(131_072, 4096));
            check(true, "Configured token limit permits tokens above the default");
            String body = "<report><group name=\"café &amp; &#x1F600;\"><package name=\"p\">"
                    + "<sourcefile name=\"A.java\">" + line(1, 1, 0)
                    + "</sourcefile></package></group></report>";
            for (String encoding : List.of("UTF-8", "UTF-16LE", "UTF-16BE", "UTF-32LE", "UTF-32BE", "ISO-8859-1", "IBM037")) {
                String document = "<?xml version=\"1.0\" encoding=\"" + encoding + "\"?>" + body;
                Files.write(xml, document.getBytes(Charset.forName(encoding)));
                List<JacocoXmlReader.Source> sources = new ArrayList<>();
                new JacocoXmlReader().read(xml, new JacocoXmlReader.Handler() {
                    @Override public void source(JacocoXmlReader.Source source) { sources.add(source); }
                    @Override public void line(int number, boolean covered) {}
                });
                equal(List.of("café & 😀"), sources.get(0).groups(), "Preserve XML decoding: " + encoding);
            }
            for (String encoding : List.of("UTF-8", "UTF-16", "UTF-16LE", "UTF-16BE", "UTF-32")) {
                Files.write(xml, ("\ufeff" + body).getBytes(Charset.forName(encoding)));
                // UTF-16/UTF-32 encoders may already emit a BOM; handle exactly one in fixtures below.
                if (encoding.equals("UTF-16") || encoding.equals("UTF-32")) {
                    Files.write(xml, body.getBytes(Charset.forName(encoding)));
                }
                readXml(xml, XmlOptions.defaults());
                check(true, "BOM/byte-order decoding: " + encoding);
            }
            Files.writeString(xml, "<?xml version='1.0' encoding='not-supported'?><report/>");
            expectIOException(() -> readXml(xml, XmlOptions.defaults()), "Unsupported encoding fails clearly");
            expectIllegalArgument(() -> new XmlOptions(0, 1), "Reject zero XML token limit");
            expectIllegalArgument(() -> new XmlOptions(1, -1), "Reject negative XML attribute limit");
        } finally {
            deleteTree(temp);
        }
    }

    private static void xmlVocabulary() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-vocabulary-tests-");
        try {
            Path xml = temp.resolve("input.xml");
            Files.writeString(xml, "<?xml version='1.0'?><!DOCTYPE report PUBLIC '-//JACOCO//DTD Report 1.1//EN' 'report.dtd'>"
                    + "<report name='fixture'><!-- retained comment --><sessioninfo id='run' start='0' dump='1'/>"
                    + "<group name='outer'><group name='inner'><package name='p'><class name='p/A' sourcefilename='A.java'>"
                    + "<method name='&lt;init&gt;' desc='()V' line='1'><counter type='INSTRUCTION' missed='0' covered='1'/></method>"
                    + "<counter type='CLASS' missed='0' covered='1'/></class><sourcefile name='A.java'>"
                    + line(1, 1, 0) + "<counter type='LINE' missed='0' covered='1'/></sourcefile>"
                    + "<counter type='METHOD' missed='0' covered='1'/></package><counter type='BRANCH' missed='0' covered='0'/>"
                    + "</group><counter type='COMPLEXITY' missed='0' covered='1'/></group>"
                    + "<counter type='INSTRUCTION' missed='0' covered='1'/></report>");
            readXml(xml, XmlOptions.defaults());
            check(true, "Accept complete standard JaCoCo vocabulary and nested aggregate groups without fetching DTD");
            for (String invalid : List.of("<report><unknown/></report>",
                    "<report extra='x'/>", "<report><sessioninfo extra='x'/></report>",
                    "<report><package name='p'><class name='p/A' extra='x'/></package></report>",
                    "<report xmlns='urn:test'/>", "<report xmlns=''/>", "<report xmlns:p='urn:test'/>",
                    "<p:report xmlns:p='urn:test'/>", "<report xml:lang='en'/>",
                    "<report><package name='p'><class xmlns:p='urn:test' name='p/A'/></package></report>",
                    "<?work data?><report/>", "<report><?work data?></report>",
                    "<report><class name='p/A'/></report>", "<report><method name='m' desc='()V'/></report>",
                    "<report><group name='g'><sessioninfo id='x' start='0' dump='1'/></group></report>")) {
                Files.writeString(xml, invalid);
                expectIOException(() -> readXml(xml, XmlOptions.defaults()), "Reject unexpected JaCoCo vocabulary/namespace/PI/nesting");
            }
        } finally {
            deleteTree(temp);
        }
    }

    private static ReportData model(Path temp, String author, Set<String> files) {
        ReportData.Totals one = new ReportData.Totals(1, 0);
        return new ReportData(temp.resolve("input.xml"), temp, "fixture", one, one, new ReportData.Totals(0, 0),
                List.of(new ReportData.Author(author, one, files)), List.of(), List.of());
    }

    private static ReportOptions options(int metadata, int rows, int members, long output, long string) {
        return new ReportOptions(metadata, rows, members, output, string);
    }

    private static void rendering() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-render-budget-tests-");
        try {
            Files.writeString(temp.resolve("input.xml"), "<report/>");
            ReportData model = model(temp, "é&😀<\"'", Set.of("A.java"));
            String html = new HtmlReportWriter().render(model);
            check(html.contains("é&amp;😀&lt;&quot;&#39;"), "Streaming escaping preserves HTML safety and Unicode");
            long bytes = html.getBytes(StandardCharsets.UTF_8).length;
            Path output = temp.resolve("report.html");
            HtmlReportWriter exact = new HtmlReportWriter(options(2_000_000, 100, 100, bytes, bytes));
            exact.write(model, output);
            equal(bytes, Files.size(output), "Exact UTF-8 output byte limit succeeds");
            equal(html, Files.readString(output), "Streamed output matches String rendering exactly");
            Files.writeString(output, "existing report");
            HtmlReportWriter tooSmall = new HtmlReportWriter(options(2_000_000, 100, 100, bytes - 1, bytes));
            expectLimit(() -> tooSmall.write(model, output), "--report-max-output-bytes");
            equal("existing report", Files.readString(output), "Output limit preserves previous report");
            HtmlReportWriter stringLimit = new HtmlReportWriter(options(2_000_000, 100, 100, bytes, bytes - 1));
            expectLimit(() -> stringLimit.render(model), "--report-max-string-bytes");
            stringLimit.write(model, output);
            equal(html, Files.readString(output), "String cap does not restrict streaming file output");
            ReportData expanding = model(temp, "&".repeat(5000), Set.of("A.java"));
            expectLimit(() -> new HtmlReportWriter(options(2_000_000, 100, 100, 20_000, 20_000))
                    .write(expanding, output), "UTF-8 bytes");
            expectLimit(() -> new HtmlReportWriter(options(1, 100, 100, bytes, bytes)).render(model), "metadata character");
            expectLimit(() -> new HtmlReportWriter(options(2_000_000, 100, 1, bytes, bytes))
                    .render(model(temp, "A", Set.of("A.java", "B.java"))), "membership limit");
            ReportData rows = new ReportData(model.xml(), model.repository(), model.revision(), model.overall(),
                    model.assigned(), model.unresolved(), model.authors(),
                    List.of(new ReportData.ResolvedFile("A.java", "A.java", model.overall(), 1)), List.of());
            expectLimit(() -> new HtmlReportWriter(options(2_000_000, 1, 100, bytes, bytes)).render(rows), "row/source-entry");
            try (var paths = Files.list(temp)) {
                check(paths.noneMatch(p -> p.getFileName().toString().startsWith(".jacoco-blame-")), "Partial HTML files are removed");
            }
            StringWriter unicode = new StringWriter();
            try (BoundedUtf8Writer writer = new BoundedUtf8Writer(unicode, 9, "test-limit")) {
                writer.write("éA");
                writer.write('\ud83d');
                writer.write('\ude00');
                writer.write("π");
            }
            equal("éA😀π", unicode.toString(), "Count multibyte characters and split surrogate pairs");
            expectIOException(() -> {
                try (BoundedUtf8Writer writer = new BoundedUtf8Writer(new StringWriter(), 100, "test-limit")) {
                    writer.write('\ud83d');
                }
            }, "Reject incomplete surrogate instead of miscounting UTF-8");
            expectIllegalArgument(() -> options(0, 1, 1, 1, 1), "Reject zero report budget");
            expectIllegalArgument(() -> options(1, 1, 1, 0, 1), "Reject zero output budget");
        } finally {
            deleteTree(temp);
        }
    }

    private static void analysisBudgets() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-report-budget-tests-");
        try {
            Path repo = temp.resolve("repository");
            Files.createDirectories(repo.resolve("p"));
            git(repo, "init", "--quiet");
            Files.writeString(repo.resolve("p/A.java"), "one\ntwo\n");
            Files.writeString(repo.resolve("p/B.java"), "one\n");
            commit(repo, "First Author", "initial");
            Files.writeString(repo.resolve("p/A.java"), "one\nchanged\n");
            commit(repo, "Second Author", "change");
            Path xml = temp.resolve("input.xml");
            Files.writeString(xml, "<report><package name='p'><sourcefile name='A.java'>" + line(1, 1, 0) + line(2, 1, 0)
                    + "</sourcefile><sourcefile name='B.java'>" + line(1, 1, 0) + "</sourcefile></package></report>");
            for (ReportOptions budget : List.of(options(1, 100, 100, 1_000_000, 1_000_000),
                    options(2_000_000, 2, 100, 1_000_000, 1_000_000), options(2_000_000, 100, 2, 1_000_000, 1_000_000))) {
                expectLimit(() -> new CoverageReportGenerator(CoverageOptions.defaults(), GitOptions.defaults(),
                        XmlOptions.defaults(), budget).analyze(xml, repo), "Report");
            }
            try (PrintStream stream = new PrintStream(new ByteArrayOutputStream())) {
                for (String flag : List.of("--xml-max-token-characters", "--xml-max-attribute-characters",
                        "--report-max-metadata-characters", "--report-max-rows", "--report-max-author-files",
                        "--report-max-output-bytes", "--report-max-string-bytes")) {
                    equal(2, Main.run(new String[]{xml.toString(), repo.toString(), flag, "0"}, stream, stream),
                            "CLI rejects invalid limit " + flag);
                }
                Path output = temp.resolve("report.html");
                equal(0, Main.run(new String[]{xml.toString(), repo.toString(), "--xml-max-token-characters", "1024",
                        "--xml-max-attribute-characters", "64", "--report-max-metadata-characters", "100000",
                        "--report-max-rows", "10", "--report-max-author-files", "10", "--report-max-output-bytes", "100000",
                        "--report-max-string-bytes", "100000", "--output", output.toString()}, stream, stream),
                        "CLI accepts configured XML/report limits");
            }
        } finally {
            deleteTree(temp);
        }
    }

    private record Child(int exit, String output) {}

    private static Child child(Path temp, Class<?> type, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx32m", "-XX:+UseSerialGC", "-cp", System.getProperty("java.class.path"), type.getName()));
        command.addAll(List.of(args));
        Path log = temp.resolve("child.log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            process.getOutputStream().close();
            check(process.waitFor(60, TimeUnit.SECONDS), "Allocation-boundary child completes within timeout");
            String output = Files.readString(log);
            check(!output.contains("OutOfMemoryError"), "Allocation boundary fails cleanly instead of exhausting heap: " + output);
            return new Child(process.exitValue(), output);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor();
            }
        }
    }

    private static void lowHeapRegressions() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-allocation-regressions-");
        try {
            Path repo = temp.resolve("repository");
            Files.createDirectories(repo);
            git(repo, "init", "--quiet");
            Files.writeString(repo.resolve("A.java"), "fixture\n");
            commit(repo, "Fixture Author", "initial");
            Path xml = temp.resolve("input.xml");
            symbolRegressions(temp, repo, xml);
            try (BufferedWriter writer = Files.newBufferedWriter(xml)) {
                writer.write("<report><group name=\"");
                for (int i = 0; i < 10000; i++) {
                    writer.write(">".repeat(4000));
                }
                writer.write("\"/></report>");
            }
            Path output = temp.resolve("report.html");
            Files.writeString(output, "existing report");
            for (boolean spill : List.of(false, true)) {
                List<String> args = new ArrayList<>(List.of(xml.toString(), repo.toString(), "--output", output.toString()));
                if (spill) {
                    args.add("--disk-spill");
                }
                Child result = child(temp, Main.class, args.toArray(String[]::new));
                equal(1, result.exit(), "Oversized attribute produces a controlled error");
                check(result.output().contains("XML attribute exceeds"), "Pre-parser attribute limit is actionable");
                equal("existing report", Files.readString(output), "Attribute rejection preserves existing report");
            }
            Child streamed = child(temp, ResourceRenderFixture.class, output.toString());
            equal(0, streamed.exit(), "Streaming renderer works within a 32 MiB heap: " + streamed.output());
            check(streamed.output().contains("String rendering rejected safely"), "String API retains its smaller bound");
            generateAuthors(repo, temp);
            Files.writeString(output, "existing report");
            Path all = temp.resolve("all.xml");
            try (BufferedWriter writer = Files.newBufferedWriter(all)) {
                writer.write("<report><package name='p'>");
                for (int file = 0; file < 20; file++) {
                    writer.write("<sourcefile name='F" + file + ".java'>");
                    for (int line = 1; line <= 200; line++) {
                        writer.write(ReportTests.line(line, 1, 0));
                    }
                    writer.write("</sourcefile>");
                }
                writer.write("</package></report>");
            }
            Child aggregate = child(temp, Main.class, all.toString(), repo.toString(), "--output", output.toString());
            equal(1, aggregate.exit(), "Report-wide metadata budget stops cross-file growth");
            check(aggregate.output().contains("Report metadata character limit exceeded"), "Global author budget has a clear diagnostic");
            equal("existing report", Files.readString(output), "Aggregate metadata rejection preserves existing report");
            StringBuilder control = new StringBuilder("<report><package name='p'><sourcefile name='F0.java'>");
            for (int line = 1; line <= 200; line++) {
                control.append(ReportTests.line(line, 1, 0));
            }
            control.append("</sourcefile></package></report>");
            Files.writeString(all, control);
            Child withinBudget = child(temp, Main.class, all.toString(), repo.toString(), "--output", output.toString());
            equal(0, withinBudget.exit(), "One-file long-author control succeeds with the same heap and defaults: "
                    + withinBudget.output());
        } finally {
            deleteTree(temp);
        }
    }

    private static void symbolRegressions(Path temp, Path repo, Path xml) throws Exception {
        Path output = temp.resolve("symbols.html");
        for (String variant : List.of("elements", "attributes", "namespaces", "instructions", "control")) {
            try (BufferedWriter writer = Files.newBufferedWriter(xml)) {
                writer.write("<report name='fixture'><package name='p'>");
                for (int i = 0; i < 400_000; i++) {
                    String symbol = "a" + i;
                    writer.write(switch (variant) {
                        case "elements" -> "<" + symbol + "/>";
                        case "attributes" -> "<class " + symbol + "='x'/>";
                        case "namespaces" -> "<class xmlns='urn:" + symbol + "'/>";
                        case "instructions" -> "<?" + symbol + " data?>";
                        default -> "<class name='p/A'/>";
                    });
                }
                writer.write("</package></report>");
            }
            for (boolean spill : List.of(false, true)) {
                Files.writeString(output, "existing report");
                List<String> args = new ArrayList<>(List.of(xml.toString(), repo.toString(), "--output", output.toString()));
                if (spill) {
                    args.add("--disk-spill");
                }
                Child result = child(temp, Main.class, args.toArray(String[]::new));
                if (variant.equals("control")) {
                    equal(0, result.exit(), "Repeated standard vocabulary succeeds under 32 MiB: " + result.output());
                } else {
                    equal(1, result.exit(), "Distinct XML " + variant + " fail cleanly under 32 MiB");
                    String diagnostic = switch (variant) {
                        case "elements" -> "Unexpected JaCoCo element";
                        case "attributes" -> "Unexpected JaCoCo attribute";
                        case "namespaces" -> "JaCoCo XML namespaces are not supported";
                        default -> "JaCoCo processing instructions are not supported";
                    };
                    check(result.output().contains(diagnostic), "Specific vocabulary rejection: " + result.output());
                    equal("existing report", Files.readString(output), "Vocabulary rejection preserves existing report");
                }
            }
        }
    }

    private static void generateAuthors(Path repo, Path temp) throws Exception {
        Path log = temp.resolve("import.log");
        Process process = new ProcessBuilder("git", "-C", repo.toString(), "fast-import", "--quiet")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8))) {
                int sequence = 0;
                String prefix = "Audit_" + "x".repeat(7000) + "_";
                for (int file = 0; file < 20; file++) {
                    StringBuilder content = new StringBuilder();
                    for (int line = 1; line <= 200; line++) {
                        content.append("line ").append(line).append('\n');
                        writer.write("commit refs/heads/audit\nauthor " + prefix + (++sequence)
                                + " <fixture@example.test> 1700000000 +0000\n"
                                + "committer Audit Fixture <fixture@example.test> 1700000000 +0000\ndata 8\nfixture\n");
                        writer.write("M 100644 inline p/F" + file + ".java\ndata " + content.length() + "\n");
                        writer.write(content.toString());
                        writer.write('\n');
                    }
                }
                writer.write("done\n");
            }
            check(process.waitFor(30, TimeUnit.SECONDS), "Temporary synthetic author history imports");
            equal(0, process.exitValue(), "Synthetic history import succeeds: " + Files.readString(log));
            git(repo, "symbolic-ref", "HEAD", "refs/heads/audit");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor();
            }
        }
    }
}
