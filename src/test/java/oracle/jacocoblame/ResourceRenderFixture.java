/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Large encoded output from small shared model data, used only in a constrained test JVM. */
public final class ResourceRenderFixture {
    private ResourceRenderFixture() {}

    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[0]);
        Path xml = output.resolveSibling("render-input.xml");
        Files.writeString(xml, "<report/>");
        String name = "é&😀".repeat(1000);
        List<ReportData.Author> authors = new ArrayList<>();
        for (int i = 0; i < 4000; i++) {
            authors.add(new ReportData.Author(name, new ReportData.Totals(1, 0), Set.of("A.java")));
        }
        ReportData report = new ReportData(xml, Path.of("repository"), "fixture",
                new ReportData.Totals(4000, 0), new ReportData.Totals(4000, 0), new ReportData.Totals(0, 0),
                authors, List.of(), List.of());
        ReportOptions options = new ReportOptions(64_000_000, 10_000, 10_000, 64L << 20, 4L << 20);
        HtmlReportWriter writer = new HtmlReportWriter(options);
        writer.write(report, output);
        if (Files.size(output) <= 32L << 20) {
            throw new AssertionError("Expected output larger than the child heap");
        }
        try {
            writer.render(report);
            throw new AssertionError("Expected String-rendering limit");
        } catch (ResourceLimitException expected) {
            if (!expected.getMessage().contains("--report-max-string-bytes")) {
                throw expected;
            }
        }
        System.out.println("Streamed " + Files.size(output) + " bytes; String rendering rejected safely");
    }
}
