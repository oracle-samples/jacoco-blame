/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import static oracle.jacocoblame.ReportTests.ThrowingAction;
import static oracle.jacocoblame.ReportTests.assertEmptyDirectory;
import static oracle.jacocoblame.ReportTests.check;
import static oracle.jacocoblame.ReportTests.commit;
import static oracle.jacocoblame.ReportTests.deleteTree;
import static oracle.jacocoblame.ReportTests.equal;
import static oracle.jacocoblame.ReportTests.expectIOException;
import static oracle.jacocoblame.ReportTests.expectIllegalArgument;
import static oracle.jacocoblame.ReportTests.git;
import static oracle.jacocoblame.ReportTests.line;
import static oracle.jacocoblame.ReportTests.report;

import java.io.ByteArrayInputStream;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Regression coverage for bounded process I/O, incremental blame, and fatal resource budgets. */
final class GitTests {
    private GitTests() {}

    static void run() throws Exception {
        processBudgets();
        cancellation();
        ranges();
        integrationLimits();
        largeBlobLowHeap();
    }

    private static GitOptions limits(long stdout, long stderr, int diagnostic, Duration timeout) {
        return new GitOptions(stdout, stderr, diagnostic, timeout, 16_384, 100_000, 2_000_000);
    }

    private static List<String> javaCommand(Class<?> type, String... args) {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), type.getName()));
        command.addAll(List.of(args));
        return command;
    }

    private static List<String> fixture(String... args) {
        return javaCommand(GitProcessFixture.class, args);
    }

    private static long drain(InputStream input) throws IOException {
        byte[] buffer = new byte[8192];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
        }
        return total;
    }

    private static void expectLimit(ThrowingAction action, String text) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected resource limit containing: " + text);
        } catch (ResourceLimitException expected) {
            check(expected.getMessage().contains(text), "Actionable resource limit: " + expected.getMessage());
        }
    }

    private static void processBudgets() throws Exception {
        GitOptions small = limits(1024, 1024, 32, Duration.ofSeconds(10));
        expectLimit(() -> GitCommand.run(fixture("stdout", "65536"), small, GitTests::drain), "stdout limit");
        expectLimit(() -> GitCommand.run(fixture("stderr", "65536"), small, GitTests::drain), "stderr limit");
        equal(1024L, GitCommand.run(fixture("stdout", "1024"), small, GitTests::drain), "Exact stdout byte limit succeeds");
        equal(0L, GitCommand.run(fixture("stderr", "1024"), small, GitTests::drain), "Exact stderr byte limit succeeds");
        equal(524288L, GitCommand.run(fixture("both", "524288"),
                limits(1 << 20, 1 << 20, 32, Duration.ofSeconds(10)), GitTests::drain),
                "Both pipes drain concurrently without deadlock");
        try {
            GitCommand.run(fixture("error", "500"), small, GitTests::drain);
            throw new AssertionError("Expected nonzero child exit");
        } catch (IOException expected) {
            check(expected.getMessage().contains("exit 7"), "Nonzero exit remains an ordinary Git error");
            check(expected.getMessage().contains("[stderr truncated]"), "Diagnostic truncation is explicit");
            check(expected.getMessage().endsWith("tail-marker"), "Retain diagnostic tail");
            check(expected.getMessage().length() < 100, "Diagnostic memory is bounded");
        }
        expectLimit(() -> GitCommand.run(fixture("stdout", "65536"), GitOptions.defaults(), input -> {
            GitRecords.read(input, '\n', 16, ignored -> {});
            return null;
        }), "record exceeds");
        List<String> records = new ArrayList<>();
        GitRecords.read(new ByteArrayInputStream("a\0b\0".getBytes(StandardCharsets.UTF_8)), 0, 16, records::add);
        equal(List.of("a", "b"), records, "NUL-delimited tree records");
        expectIOException(() -> GitRecords.read(new ByteArrayInputStream(new byte[]{(byte) 0xff, 10}),
                '\n', 16, ignored -> {}), "Reject malformed UTF-8");
        expectIOException(() -> GitRecords.read(new ByteArrayInputStream(new byte[]{'a'}),
                '\n', 16, ignored -> {}), "Reject unterminated records");
        expectIllegalArgument(() -> limits(0, 1, 1, Duration.ofSeconds(1)), "Reject zero output limit");
        expectIllegalArgument(() -> limits(1, 1, 1, Duration.ZERO), "Reject zero timeout");
        expectIllegalArgument(() -> limits(1, 1, 1, Duration.ofSeconds(Long.MAX_VALUE)), "Reject timeout overflow");
    }

    private static void cancellation() throws Exception {
        List<Long> timedOut = new ArrayList<>();
        expectLimit(() -> GitCommand.run(fixture("descendant"),
                limits(1024, 1024, 32, Duration.ofSeconds(2)), input -> {
                    GitRecords.read(input, '\n', 32, line -> timedOut.add(Long.parseLong(line)));
                    return null;
                }), "timed out");
        equal(2, timedOut.size(), "Timeout fixture started a parent and descendant");
        for (long pid : timedOut) {
            assertStopped(pid);
        }

        List<Long> exitedParent = new ArrayList<>();
        try {
            GitCommand.run(fixture("orphan"), limits(1024, 1024, 32, Duration.ofSeconds(5)), input -> {
                GitRecords.read(input, '\n', 32, line -> exitedParent.add(Long.parseLong(line)));
                return null;
            });
            equal(2, exitedParent.size(), "An inherited pipe does not hang readers after the owning process exits");
            assertStopped(exitedParent.get(0));
        } finally {
            // A child orphaned before discovery needs OS process-group isolation; clean up this test's known PID.
            if (exitedParent.size() == 2) {
                ProcessHandle.of(exitedParent.get(1)).ifPresent(ProcessHandle::destroyForcibly);
                assertStopped(exitedParent.get(1));
            }
        }

        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<IOException> error = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        List<Long> pids = new ArrayList<>();
        Thread caller = new Thread(() -> {
            try {
                GitCommand.run(fixture("hang"), limits(1024, 1024, 32, Duration.ofSeconds(15)), input -> {
                    GitRecords.read(input, '\n', 32, line -> {
                        pids.add(Long.parseLong(line));
                        ready.countDown();
                    });
                    return null;
                });
            } catch (IOException e) {
                error.set(e);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        }, "git-interruption-test");
        caller.start();
        try {
            check(ready.await(5, TimeUnit.SECONDS), "Interruption fixture is reading output");
            caller.interrupt();
            caller.join(7000);
            check(!caller.isAlive(), "Interrupted command and reader tasks finish");
            check(error.get() != null && error.get().getMessage().contains("Interrupted"), "Interruption is reported");
            check(interrupted.get(), "Caller interrupt status is preserved");
            for (long pid : pids) {
                assertStopped(pid);
            }
        } finally {
            caller.interrupt();
            caller.join(7000);
        }
        check(Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.isAlive()
                && t.getName().equals("jacoco-git-output")), "No output-reader threads remain");
    }

    private static void assertStopped(long pid) throws Exception {
        var handle = ProcessHandle.of(pid);
        if (handle.isPresent() && handle.get().isAlive()) {
            handle.get().onExit().get(3, TimeUnit.SECONDS);
        }
        check(ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true), "Child process is stopped: " + pid);
    }

    private static void ranges() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-blame-ranges-tests-");
        try {
            CoverageOptions storage = new CoverageOptions(1, true, temp, 1_000_000);
            String a = "a".repeat(40);
            String b = "b".repeat(40);
            String output = a + " 1 3 2\nauthor Alice Example\nfilename A.java\n"
                    + b + " 1 1 2\nauthor Bob Example\nfilename A.java\n"
                    + a + " 3 5 2\nfilename A.java\n";
            try (BlameRanges ranges = new BlameRanges(storage, new SpillBudget(storage.maxSpillBytes()))) {
                readBlame(output, GitOptions.defaults(), ranges);
                ranges.prepare();
                for (int line = 1; line <= 6; line++) {
                    equal(line <= 2 ? "Bob Example" : "Alice Example", ranges.authorAt(line),
                            "Sort ranges and reuse suppressed commit metadata");
                }
                check(ranges.authorAt(7) == null, "Lines outside the commit remain unresolved");
                ranges.drain();
            }
            assertEmptyDirectory(temp, "Sorted blame ranges release spill files");
            try (BlameRanges ranges = new BlameRanges(storage, new SpillBudget(storage.maxSpillBytes()))) {
                readBlame(a + " 1 1 2147483647\nauthor A\nfilename A.java\n", GitOptions.defaults(), ranges);
                ranges.prepare();
                equal("A", ranges.authorAt(Integer.MAX_VALUE), "Huge ranges are not expanded into line maps");
                ranges.drain();
            }
            for (String invalid : List.of(a + " 1 1 1\nauthor Alice Example\n",
                    a + " 1 1 1\nfilename A.java\n",
                    a + " 1 2147483647 2\nauthor Alice Example\nfilename A.java\n")) {
                try (BlameRanges ranges = new BlameRanges(storage, new SpillBudget(storage.maxSpillBytes()))) {
                    expectIOException(() -> readBlame(invalid, GitOptions.defaults(), ranges), "Reject incomplete or invalid blame");
                }
            }
            try (BlameRanges ranges = new BlameRanges(storage, new SpillBudget(storage.maxSpillBytes()))) {
                readBlame(a + " 1 1 3\nauthor A\nfilename A.java\n"
                        + b + " 1 3 2\nauthor B\nfilename A.java\n", GitOptions.defaults(), ranges);
                ranges.prepare();
                expectIOException(ranges::drain, "Reject overlapping blame ranges");
            }
            try (BlameRanges ranges = new BlameRanges(storage, new SpillBudget(storage.maxSpillBytes()))) {
                readBlame(a + " 1 2 1\nauthor A\nfilename A.java\n", GitOptions.defaults(), ranges);
                expectIOException(ranges::prepare, "Reject missing leading blame range");
            }
            assertEmptyDirectory(temp, "Malformed ranges clean all temporary files");

            CoverageOptions quota = new CoverageOptions(1, true, temp, 40);
            SpillBudget shared = new SpillBudget(quota.maxSpillBytes());
            try (SortedRecordStore coverage = new SortedRecordStore(quota, shared)) {
                coverage.add(0, 1, true);
                coverage.add(0, 2, true);
                try (SortedRecordStore.Cursor cursor = coverage.sorted();
                     SortedRecordStore blame = new SortedRecordStore(quota, shared)) {
                    check(cursor.next(), "Coverage spill remains live during blame sorting");
                    blame.add(1, 1, false);
                    blame.add(2, 2, false);
                    expectLimit(blame::sorted, "storage limit");
                }
            }
            assertEmptyDirectory(temp, "Shared quota failure releases both stores");
        } finally {
            deleteTree(temp);
        }
    }

    private static void readBlame(String text, GitOptions options, BlameRanges ranges) throws IOException {
        new IncrementalBlameReader(options, ranges).read(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static void integrationLimits() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-git-limits-tests-");
        try {
            Path repo = temp.resolve("repository");
            Files.createDirectories(repo.resolve("p"));
            git(repo, "init", "--quiet");
            Files.writeString(repo.resolve("p/A.java"), "first\nsecond\n");
            Files.writeString(repo.resolve("p/B.java"), "other\n");
            commit(repo, "Original Author", "initial");
            Files.writeString(repo.resolve("p/A.java"), "first\nchanged\n");
            commit(repo, "A".repeat(1000), "modify second line");
            Path xml = temp.resolve("jacoco.xml");
            Files.writeString(xml, report("A.java", line(1, 1, 0)));
            Path output = temp.resolve("report.html");
            Files.writeString(output, "existing report");
            GitOptions defaults = GitOptions.defaults();
            List<GitOptions> limits = List.of(
                    limits(512, 1 << 20, 64, Duration.ofSeconds(10)),
                    new GitOptions(defaults.maxStdoutBytes(), defaults.maxStderrBytes(), 64, Duration.ofSeconds(10), 256, 100_000, 2_000_000),
                    new GitOptions(defaults.maxStdoutBytes(), defaults.maxStderrBytes(), 64, Duration.ofSeconds(10), 16384, 1, 2_000_000),
                    new GitOptions(defaults.maxStdoutBytes(), defaults.maxStderrBytes(), 64, Duration.ofSeconds(10), 16384, 3, 2_000_000),
                    new GitOptions(defaults.maxStdoutBytes(), defaults.maxStderrBytes(), 64, Duration.ofSeconds(10), 16384, 100_000, 200));
            for (GitOptions limit : limits) {
                expectLimit(() -> new CoverageReportGenerator(CoverageOptions.defaults(), limit)
                        .generate(xml, repo, output), "Git");
                equal("existing report", Files.readString(output), "Git resource failure preserves existing report");
            }
            expectLimit(() -> new CoverageReportGenerator(new CoverageOptions(1, false, null, 1024))
                    .analyze(xml, repo), "Enable --disk-spill");
            Path spill = temp.resolve("spill");
            Files.createDirectories(spill);
            ReportData result = new CoverageReportGenerator(new CoverageOptions(1, true, spill, 1_000_000)).analyze(xml, repo);
            equal("Original Author", result.authors().get(0).name(), "Real out-of-order blame attributes the requested raw line");
            assertEmptyDirectory(spill, "Real blame spill storage is cleaned");
            try (PrintStream stream = new PrintStream(new ByteArrayOutputStream())) {
                equal(1, Main.run(new String[]{xml.toString(), repo.toString(), "--git-max-stdout-bytes", "512",
                        "--output", output.toString()}, stream, stream), "CLI resource errors fail the report");
                for (String option : List.of("--git-max-stdout-bytes", "--git-max-stderr-bytes", "--git-diagnostic-bytes",
                        "--git-timeout-seconds", "--git-max-record-bytes", "--git-max-metadata-entries", "--git-max-metadata-characters")) {
                    equal(2, Main.run(new String[]{xml.toString(), repo.toString(), option, "0"}, stream, stream),
                            "CLI validates Git resource setting " + option);
                }
            }
            // Ordinary Git errors retain the established unresolved-file behavior.
            String blob = git(repo, "rev-parse", "HEAD~1:p/A.java").strip();
            Files.delete(repo.resolve(".git/objects").resolve(blob.substring(0, 2)).resolve(blob.substring(2)));
            ReportData unresolved = new CoverageReportGenerator().analyze(xml, repo);
            equal(1L, unresolved.unresolved().total(), "Ordinary blame error marks file unresolved");
            equal(0L, unresolved.assigned().total(), "Failed blame does not partially attribute lines");
        } finally {
            deleteTree(temp);
        }
    }

    private static void largeBlobLowHeap() throws Exception {
        Path temp = Files.createTempDirectory("jacoco-large-blob-tests-");
        try {
            Path repo = temp.resolve("repository");
            Files.createDirectories(repo.resolve("p"));
            git(repo, "init", "--quiet");
            // Large data exists only in this disposable repository, never in the project checkout.
            try (BufferedWriter writer = Files.newBufferedWriter(repo.resolve("p/A.java"))) {
                String chunk = "a".repeat(4000);
                for (int i = 0; i < 10_000; i++) {
                    writer.write(chunk);
                }
                writer.write('\n');
            }
            try (BufferedWriter writer = Files.newBufferedWriter(repo.resolve("p/B.java"))) {
                for (int i = 0; i < 500_000; i++) {
                    writer.write("b\n");
                }
            }
            commit(repo, "Large Blob Author", "runtime-generated large single line");
            Path xml = temp.resolve("jacoco.xml");
            Files.writeString(xml, "<report><package name=\"p\"><sourcefile name=\"A.java\">"
                    + line(1, 1, 0) + "</sourcefile><sourcefile name=\"B.java\">" + line(500_000, 1, 0)
                    + "</sourcefile></package></report>");
            Path jvmTemp = temp.resolve("jvm-temp");
            Files.createDirectories(jvmTemp);
            List<String> command = javaCommand(Main.class, xml.toString(), repo.toString(),
                    "--output", temp.resolve("report.html").toString());
            command.add(1, "-Xmx32m");
            command.add(2, "-Djava.io.tmpdir=" + jvmTemp);
            Path log = temp.resolve("child.log");
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                process.getOutputStream().close();
                check(process.waitFor(60, TimeUnit.SECONDS), "Large tracked blob finishes within bounded time");
                String message = Files.readString(log);
                equal(0, process.exitValue(), "40 MB source line and 500,000-line range work under a 32 MiB Java heap: " + message);
                check(message.contains("2 attributed lines, 0 unresolved lines"), "Large blob and range attribution is exact");
                check(!message.contains("OutOfMemoryError"), "Large source contents are not captured in Java memory");
                assertEmptyDirectory(jvmTemp, "Git pipe processing creates no temporary stdout/stderr files");
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly().waitFor();
                }
            }
        } finally {
            deleteTree(temp);
        }
    }
}
