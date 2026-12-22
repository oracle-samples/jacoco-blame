/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Consumes both process pipes concurrently, enforcing deadlines and byte budgets before parsing. */
final class GitCommand {
    @FunctionalInterface
    interface OutputReader<T> {
        T read(InputStream input) throws IOException;
    }

    private GitCommand() {}

    static <T> T run(List<String> command, GitOptions options, OutputReader<T> reader) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        long deadline = System.nanoTime() + options.commandTimeout().toNanos();
        Process process = builder.start();
        try (Running running = new Running(process)) {
            ExecutorCompletionService<Void> completion = new ExecutorCompletionService<>(running.readers);
            AtomicReference<T> result = new AtomicReference<>();
            DiagnosticTail diagnostic = new DiagnosticTail((int) Math.min(options.maxDiagnosticBytes(), options.maxStderrBytes()));
            running.tasks.add(completion.submit(() -> {
                try (InputStream input = new LimitedInput(process.getInputStream(), options.maxStdoutBytes(), "stdout", process)) {
                    result.set(reader.read(input));
                }
                return null;
            }));
            running.tasks.add(completion.submit(() -> {
                try (InputStream input = new LimitedInput(process.getErrorStream(), options.maxStderrBytes(), "stderr", process)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        diagnostic.append(buffer, count);
                    }
                }
                return null;
            }));
            process.getOutputStream().close();
            try {
                for (int completed = 0; completed < 2; completed++) {
                    Future<Void> task = completion.poll(remaining(deadline, options), TimeUnit.NANOSECONDS);
                    if (task == null) {
                        throw timeout(options);
                    }
                    task.get();
                }
                if (!process.waitFor(remaining(deadline, options), TimeUnit.NANOSECONDS)) {
                    throw timeout(options);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for Git", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new IOException("Git output reader failed", cause);
            }
            if (process.exitValue() != 0) {
                throw new IOException("Git failed (exit " + process.exitValue() + "): " + diagnostic.text());
            }
            return result.get();
        }
    }

    private static long remaining(long deadline, GitOptions options) throws ResourceLimitException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw timeout(options);
        }
        return remaining;
    }

    private static ResourceLimitException timeout(GitOptions options) {
        return new ResourceLimitException("Git command timed out after " + options.commandTimeout().toMillis()
                + " ms. Increase --git-timeout-seconds if necessary.");
    }

    private static final class LimitedInput extends FilterInputStream {
        private final long maximum;
        private final String stream;
        private final Process process;
        private long consumed;

        LimitedInput(InputStream input, long maximum, String stream, Process process) {
            super(input);
            this.maximum = maximum;
            this.stream = stream;
            this.process = process;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Interrupted while reading Git " + stream);
            }
            if (length == 0) {
                return 0;
            }
            long remaining = maximum - consumed;
            int requested = remaining >= length ? length : (int) remaining + 1;
            int ready;
            while ((ready = in.available()) == 0) {
                if (!process.isAlive()) {
                    // Recheck after exit to include the process's final writes. Do not wait on an orphan's pipe.
                    if (in.available() == 0) {
                        return -1;
                    }
                    continue;
                }
                try {
                    process.waitFor(10, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    InterruptedIOException interrupted = new InterruptedIOException("Interrupted while reading Git " + stream);
                    interrupted.initCause(e);
                    throw interrupted;
                }
            }
            // Never block a reader in a native pipe read; interruption/cleanup must remain bounded.
            int count = in.read(buffer, offset, Math.min(requested, ready));
            if (count > remaining) {
                throw new ResourceLimitException("Git " + stream + " limit exceeded (" + maximum
                        + " bytes). Increase --git-max-" + stream + "-bytes.");
            }
            if (count > 0) {
                consumed += count;
            }
            return count;
        }
    }

    private static final class DiagnosticTail {
        private final byte[] bytes;
        private int next;
        private int size;
        private boolean truncated;

        DiagnosticTail(int capacity) {
            bytes = new byte[capacity];
        }

        void append(byte[] input, int count) {
            for (int i = 0; i < count; i++) {
                if (size == bytes.length) {
                    truncated = true;
                } else {
                    size++;
                }
                bytes[next] = input[i];
                next = (next + 1) % bytes.length;
            }
        }

        String text() {
            byte[] ordered = new byte[size];
            int start = size == bytes.length ? next : 0;
            for (int i = 0; i < size; i++) {
                ordered[i] = bytes[(start + i) % bytes.length];
            }
            return (truncated ? "[stderr truncated] " : "") + new String(ordered, StandardCharsets.UTF_8).strip();
        }
    }

    private static final class Running implements AutoCloseable {
        private final Process process;
        private final ExecutorService readers = Executors.newFixedThreadPool(2, task -> {
            Thread thread = new Thread(task, "jacoco-git-output");
            thread.setDaemon(true);
            return thread;
        });
        private final List<Future<?>> tasks = new ArrayList<>();

        Running(Process process) {
            this.process = process;
        }

        @Override
        public void close() throws IOException {
            boolean interrupted = Thread.interrupted();
            IOException failure = null;
            try {
                if (process.isAlive()) {
                    try {
                        for (ProcessHandle child : process.descendants().toList()) {
                            if (child.isAlive()) {
                                child.destroyForcibly();
                            }
                        }
                    } catch (RuntimeException e) {
                        failure = new IOException("Unable to terminate Git descendants during cleanup", e);
                    }
                    process.destroyForcibly();
                }
                for (Future<?> task : tasks) {
                    task.cancel(true);
                }
                readers.shutdownNow();
                failure = closeStream(process.getInputStream(), failure);
                failure = closeStream(process.getErrorStream(), failure);
                failure = closeStream(process.getOutputStream(), failure);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                boolean stopped = false;
                while (!stopped && deadline - System.nanoTime() > 0) {
                    try {
                        stopped = readers.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (!stopped) {
                    failure = accumulate(failure, new IOException("Git output readers did not stop during cleanup"));
                }
                while (process.isAlive() && deadline - System.nanoTime() > 0) {
                    try {
                        process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (process.isAlive()) {
                    failure = accumulate(failure, new IOException("Git process did not stop during cleanup"));
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failure != null) {
                throw failure;
            }
        }

        private static IOException closeStream(Closeable stream, IOException failure) {
            try {
                stream.close();
            } catch (IOException e) {
                return accumulate(failure, e);
            }
            return failure;
        }

        private static IOException accumulate(IOException failure, IOException next) {
            if (failure == null) {
                return next;
            }
            failure.addSuppressed(next);
            return failure;
        }
    }
}
