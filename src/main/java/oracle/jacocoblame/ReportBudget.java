/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

/** One analysis-wide admission budget; per-file Git dictionary resets never reset these counters. */
final class ReportBudget {
    private final ReportOptions options;
    private int characters;
    private int rows;
    private int sources;
    private int memberships;

    ReportBudget(ReportOptions options) {
        this.options = options;
    }

    void text(String value) throws ResourceLimitException {
        characters(value.length());
    }

    void characters(long count) throws ResourceLimitException {
        if (count > options.maxMetadataCharacters() - characters) {
            throw new ResourceLimitException("Report metadata character limit exceeded ("
                    + options.maxMetadataCharacters() + "). Increase --report-max-metadata-characters.");
        }
        characters += (int) count;
    }

    void source() throws ResourceLimitException {
        if (sources == options.maxRows()) {
            throw rowLimit();
        }
        sources++;
    }

    void row(String... fields) throws ResourceLimitException {
        if (rows == options.maxRows()) {
            throw rowLimit();
        }
        for (String field : fields) {
            text(field);
        }
        rows++;
    }

    void membership() throws ResourceLimitException {
        if (memberships == options.maxAuthorFileMemberships()) {
            throw new ResourceLimitException("Report author/file membership limit exceeded ("
                    + options.maxAuthorFileMemberships() + "). Increase --report-max-author-files.");
        }
        memberships++;
    }

    private ResourceLimitException rowLimit() {
        return new ResourceLimitException("Report row/source-entry limit exceeded ("
                + options.maxRows() + "). Increase --report-max-rows.");
    }

    /** Apply the same public-model budgets to callers that constructed ReportData directly. */
    static void validate(ReportData report, ReportOptions options) throws ResourceLimitException {
        ReportBudget budget = new ReportBudget(options);
        budget.text(report.xml().toString());
        budget.text(report.repository().toString());
        budget.text(report.revision());
        for (ReportData.Author author : report.authors()) {
            budget.row(author.name());
            for (String ignored : author.files()) {
                budget.membership();
            }
        }
        for (ReportData.ResolvedFile file : report.resolvedFiles()) {
            budget.row(file.source(), file.repositoryFile());
        }
        for (ReportData.UnresolvedCoverage failure : report.unresolvedCoverage()) {
            budget.row(failure.source(), failure.repositoryFile(), failure.reason());
        }
    }
}
