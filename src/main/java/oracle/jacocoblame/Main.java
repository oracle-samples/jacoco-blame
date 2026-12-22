/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;

/** Command-line wrapper; library consumers should call CoverageReportGenerator directly. */
public final class Main {
    private static final String USAGE = "Usage: java -jar jacoco-blame-1.0.0-SNAPSHOT.jar "
            + "<jacoco.xml> <git-repo> [-o|--output report.html] [--revision commit] "
            + "[--buffer-records count] [--disk-spill] [--spill-directory path] [--max-spill-bytes bytes] "
            + "[--git-max-stdout-bytes bytes] [--git-max-stderr-bytes bytes] [--git-diagnostic-bytes bytes] "
            + "[--git-timeout-seconds seconds] [--git-max-record-bytes bytes] "
            + "[--git-max-metadata-entries count] [--git-max-metadata-characters count] "
            + "[--xml-max-token-characters count] [--xml-max-attribute-characters count] "
            + "[--report-max-metadata-characters count] [--report-max-rows count] "
            + "[--report-max-author-files count] [--report-max-output-bytes bytes] [--report-max-string-bytes bytes]";

    private Main() {}

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 1 && (args[0].equals("--help") || args[0].equals("-h"))) {
            out.println(USAGE);
            return 0;
        }
        if (args.length < 2) {
            err.println(USAGE);
            return 2;
        }
        Path output = Path.of("jacoco-blame-report.html");
        String revision = "HEAD";
        int bufferRecords = CoverageOptions.DEFAULT_BUFFER_RECORDS;
        boolean diskSpill = false;
        Path spillDirectory = null;
        long maxSpillBytes = CoverageOptions.DEFAULT_MAX_SPILL_BYTES;
        GitOptions gitDefaults = GitOptions.defaults();
        long maxGitStdout = gitDefaults.maxStdoutBytes();
        long maxGitStderr = gitDefaults.maxStderrBytes();
        int diagnosticBytes = gitDefaults.maxDiagnosticBytes();
        Duration gitTimeout = gitDefaults.commandTimeout();
        int gitRecordBytes = gitDefaults.maxRecordBytes();
        int gitMetadataEntries = gitDefaults.maxMetadataEntries();
        int gitMetadataCharacters = gitDefaults.maxMetadataCharacters();
        XmlOptions xmlDefaults = XmlOptions.defaults();
        int xmlTokenCharacters = xmlDefaults.maxTokenCharacters();
        int xmlAttributeCharacters = xmlDefaults.maxAttributeCharacters();
        ReportOptions reportDefaults = ReportOptions.defaults();
        int reportMetadataCharacters = reportDefaults.maxMetadataCharacters();
        int reportRows = reportDefaults.maxRows();
        int reportAuthorFiles = reportDefaults.maxAuthorFileMemberships();
        long reportOutputBytes = reportDefaults.maxOutputBytes();
        long reportStringBytes = reportDefaults.maxStringBytes();
        try {
            for (int i = 2; i < args.length; i++) {
                if (args[i].equals("--disk-spill")) {
                    diskSpill = true;
                    continue;
                }
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("Missing option value: " + args[i]);
                }
                switch (args[i]) {
                    case "-o", "--output" -> output = Path.of(args[++i]);
                    case "--revision" -> revision = args[++i];
                    case "--buffer-records" -> bufferRecords = Integer.parseInt(args[++i]);
                    case "--spill-directory" -> spillDirectory = Path.of(args[++i]);
                    case "--max-spill-bytes" -> maxSpillBytes = Long.parseLong(args[++i]);
                    case "--git-max-stdout-bytes" -> maxGitStdout = Long.parseLong(args[++i]);
                    case "--git-max-stderr-bytes" -> maxGitStderr = Long.parseLong(args[++i]);
                    case "--git-diagnostic-bytes" -> diagnosticBytes = Integer.parseInt(args[++i]);
                    case "--git-timeout-seconds" -> gitTimeout = Duration.ofSeconds(Long.parseLong(args[++i]));
                    case "--git-max-record-bytes" -> gitRecordBytes = Integer.parseInt(args[++i]);
                    case "--git-max-metadata-entries" -> gitMetadataEntries = Integer.parseInt(args[++i]);
                    case "--git-max-metadata-characters" -> gitMetadataCharacters = Integer.parseInt(args[++i]);
                    case "--xml-max-token-characters" -> xmlTokenCharacters = Integer.parseInt(args[++i]);
                    case "--xml-max-attribute-characters" -> xmlAttributeCharacters = Integer.parseInt(args[++i]);
                    case "--report-max-metadata-characters" -> reportMetadataCharacters = Integer.parseInt(args[++i]);
                    case "--report-max-rows" -> reportRows = Integer.parseInt(args[++i]);
                    case "--report-max-author-files" -> reportAuthorFiles = Integer.parseInt(args[++i]);
                    case "--report-max-output-bytes" -> reportOutputBytes = Long.parseLong(args[++i]);
                    case "--report-max-string-bytes" -> reportStringBytes = Long.parseLong(args[++i]);
                    default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
                }
            }
            CoverageOptions options = new CoverageOptions(bufferRecords, diskSpill, spillDirectory, maxSpillBytes);
            GitOptions gitOptions = new GitOptions(maxGitStdout, maxGitStderr, diagnosticBytes, gitTimeout,
                    gitRecordBytes, gitMetadataEntries, gitMetadataCharacters);
            XmlOptions xmlOptions = new XmlOptions(xmlTokenCharacters, xmlAttributeCharacters);
            ReportOptions reportOptions = new ReportOptions(reportMetadataCharacters, reportRows, reportAuthorFiles,
                    reportOutputBytes, reportStringBytes);
            ReportData report = new CoverageReportGenerator(options, gitOptions, xmlOptions, reportOptions)
                    .analyze(Path.of(args[0]), Path.of(args[1]), revision);
            new HtmlReportWriter(reportOptions).write(report, output);
            out.println("Wrote " + output.toAbsolutePath() + " (" + report.assigned().total()
                    + " attributed lines, " + report.unresolved().total() + " unresolved lines)");
            return 0;
        } catch (IllegalArgumentException e) {
            err.println("Error: " + e.getMessage());
            err.println(USAGE);
            return 2;
        } catch (IOException e) {
            err.println("Error: " + e.getMessage());
            return 1;
        }
    }
}
