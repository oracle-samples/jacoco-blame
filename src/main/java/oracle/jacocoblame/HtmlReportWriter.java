/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Objects;
import oracle.jacocoblame.ReportData.Totals;

/** Renders a report without network assets; all Git/XML-derived text is HTML-escaped. */
public final class HtmlReportWriter {
    private final ReportOptions options;

    public HtmlReportWriter() {
        this(ReportOptions.defaults());
    }

    public HtmlReportWriter(ReportOptions options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    /** Write atomically where supported, leaving any existing report intact if rendering fails. */
    public void write(ReportData report, Path output) throws IOException {
        Objects.requireNonNull(report, "report");
        Objects.requireNonNull(output, "output");
        Path destination = output.toAbsolutePath().normalize();
        if (destination.equals(report.xml())
                || (Files.exists(destination) && Files.isSameFile(destination, report.xml()))) {
            throw new IOException("Output must not overwrite the JaCoCo XML input");
        }
        ReportBudget.validate(report, options);
        Files.createDirectories(destination.getParent());
        Path temporary = Files.createTempFile(destination.getParent(), ".jacoco-blame-", ".html");
        try {
            try (Writer html = new BoundedUtf8Writer(Files.newBufferedWriter(temporary, StandardCharsets.UTF_8),
                    options.maxOutputBytes(), "--report-max-output-bytes")) {
                renderTo(report, html);
            }
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Return bounded HTML for adapters that require a String; write() streams directly to disk. */
    public String render(ReportData report) throws IOException {
        Objects.requireNonNull(report, "report");
        ReportBudget.validate(report, options);
        StringWriter output = new StringWriter(1024);
        long limit = Math.min(options.maxStringBytes(), options.maxOutputBytes());
        String option = options.maxStringBytes() <= options.maxOutputBytes()
                ? "--report-max-string-bytes" : "--report-max-output-bytes";
        try (Writer html = new BoundedUtf8Writer(output, limit, option)) {
            renderTo(report, html);
        }
        return output.toString();
    }

    private static void renderTo(ReportData report, Writer html) throws IOException {
        html.append("<!doctype html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">");
        html.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<title>JaCoCo Coverage by Author</title><style>").append(resource("report.css"))
                .append("</style></head><body><main><h1>JaCoCo Coverage by Author</h1><dl>");
        metadata(html, "Repository", report.repository().toString());
        metadata(html, "Commit", report.revision());
        metadata(html, "JaCoCo XML", report.xml().toString());
        html.append("</dl><p>Line coverage: a line is covered when at least one instruction executed. ")
                .append("Sources must match the selected commit.</p><div class=\"totals\">");
        summary(html, "Overall", report.overall());
        summary(html, "Attributed", report.assigned());
        summary(html, "Unresolved", report.unresolved());
        html.append("</div><h2>Coverage by Author</h2>")
                .append("<p>based on <code>git blame</code> (user who last edited each line)</p>")
                .append("<p>Author totals include attributed lines only.</p>");
        table(html, "coverage-by-author-table", "Coverage by Author", 2, "desc",
                "Author", "Covered", "Missed", "Total", "Coverage", "Files");
        for (ReportData.Author author : report.authors()) {
            html.append("<tr>");
            cell(html, author.name());
            counts(html, author.totals());
            number(html, author.files().size());
            html.append("</tr>");
        }
        endTable(html);
        html.append("<details id=\"resolved-files-section\"><summary>Resolved Files (")
                .append(String.valueOf(report.resolvedFiles().size())).append(")</summary>");
        table(html, "resolved-files-table", "Resolved Files", 0, "asc",
                "JaCoCo Source", "Repository File", "Covered", "Missed", "Total", "Coverage", "Attributed Lines");
        for (ReportData.ResolvedFile file : report.resolvedFiles()) {
            html.append("<tr>");
            cell(html, file.source());
            cell(html, file.repositoryFile());
            counts(html, file.totals());
            number(html, file.attributedLines());
            html.append("</tr>");
        }
        endTable(html);
        html.append("</details><details id=\"unresolved-coverage-section\"><summary>Unresolved Coverage (")
                .append(String.valueOf(report.unresolvedCoverage().size())).append(")</summary>");
        table(html, "unresolved-coverage-table", "Unresolved Coverage", 0, "asc",
                "JaCoCo Source", "Repository File", "Reason", "Covered", "Missed", "Total", "Coverage");
        for (ReportData.UnresolvedCoverage failure : report.unresolvedCoverage()) {
            html.append("<tr>");
            cell(html, failure.source());
            cell(html, failure.repositoryFile());
            cell(html, failure.reason());
            counts(html, failure.totals());
            html.append("</tr>");
        }
        endTable(html);
        html.append("</details></main><script>").append(resource("report.js"))
                .append("</script></body></html>\n");
    }

    private static void metadata(Writer html, String key, String value) throws IOException {
        html.append("<dt>").append(key).append("</dt><dd>");
        escape(html, value);
        html.append("</dd>");
    }

    private static void summary(Writer html, String title, Totals totals) throws IOException {
        html.append("<section><h2>").append(title).append("</h2><p><strong>")
                .append(percent(totals)).append("</strong></p><p>").append(String.valueOf(totals.covered()))
                .append(" covered / ").append(String.valueOf(totals.missed())).append(" missed / ")
                .append(String.valueOf(totals.total())).append(" total</p></section>");
    }

    private static void table(Writer html, String id, String label, int column, String direction,
                              String... headers) throws IOException {
        html.append("<div class=\"table-scroll\" role=\"region\" tabindex=\"0\" aria-label=\"")
                .append(label).append("\"><table id=\"").append(id)
                .append("\" data-default-sort-column=\"").append(String.valueOf(column))
                .append("\" data-default-sort-direction=\"").append(direction).append("\"><thead><tr>");
        for (int i = 0; i < headers.length; i++) {
            html.append("<th scope=\"col\" aria-sort=\"")
                    .append(i == column ? (direction.equals("asc") ? "ascending" : "descending") : "none")
                    .append("\"><button type=\"button\" data-column=\"").append(String.valueOf(i)).append("\">")
                    .append(headers[i]).append("</button></th>");
        }
        html.append("</tr></thead><tbody>");
    }

    private static void endTable(Writer html) throws IOException {
        html.append("</tbody></table></div>");
    }

    private static void cell(Writer html, String value) throws IOException {
        html.append("<td>");
        escape(html, value);
        html.append("</td>");
    }

    private static void number(Writer html, long value) throws IOException {
        html.append("<td data-sort-number=\"").append(String.valueOf(value)).append("\">").append(String.valueOf(value)).append("</td>");
    }

    private static void counts(Writer html, Totals totals) throws IOException {
        number(html, totals.covered());
        number(html, totals.missed());
        number(html, totals.total());
        html.append("<td data-sort-number=\"").append(String.valueOf(totals.percentage())).append("\">")
                .append(percent(totals)).append("</td>");
    }

    private static String percent(Totals totals) {
        return String.format(Locale.ROOT, "%.1f%%", totals.percentage());
    }

    private static String resource(String name) throws IOException {
        try (InputStream stream = HtmlReportWriter.class.getResourceAsStream(name)) {
            if (stream == null) {
                throw new IOException("Missing report resource: " + name);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void escape(Writer html, String value) throws IOException {
        int start = 0;
        for (int i = 0; i < value.length(); i++) {
            String replacement = switch (value.charAt(i)) {
                case '&' -> "&amp;";
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                case '"' -> "&quot;";
                case '\'' -> "&#39;";
                default -> null;
            };
            if (replacement != null) {
                html.write(value, start, i - start);
                html.write(replacement);
                start = i + 1;
            }
        }
        html.write(value, start, value.length() - start);
    }
}
