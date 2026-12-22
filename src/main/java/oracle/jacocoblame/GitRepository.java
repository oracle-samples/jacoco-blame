/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Reads a fixed commit, so dirty working files cannot shift coverage attribution. */
final class GitRepository {
    private final Path root;
    private final String revision;
    private final GitOptions options;
    private final CoverageOptions storage;
    private final SpillBudget budget;

    GitRepository(Path directory, String requestedRevision, GitOptions options,
                  CoverageOptions storage, SpillBudget budget) throws IOException {
        this.options = options;
        this.storage = storage;
        this.budget = budget;
        root = Path.of(scalar(directory, "rev-parse", "--show-toplevel").strip()).toRealPath();
        revision = scalar(root, "rev-parse", "--verify", "--end-of-options", requestedRevision + "^{commit}").strip();
        if (!revision.matches("[0-9a-f]{40,64}")) {
            throw new IOException("Git did not return a commit ID");
        }
    }

    Path root() {
        return root;
    }

    String revision() {
        return revision;
    }

    List<String> files() throws IOException {
        List<String> files = new ArrayList<>();
        GitMetadata metadata = new GitMetadata(options);
        run(root, input -> {
            GitRecords.read(input, 0, options.maxRecordBytes(), entry -> {
                int tab = entry.indexOf('\t');
                // Only ordinary tracked blobs; exclude symlinks and submodule pointers.
                if (tab >= 0 && (entry.startsWith("100644 blob ") || entry.startsWith("100755 blob "))) {
                    String path = entry.substring(tab + 1);
                    metadata.add(path);
                    files.add(path);
                }
            });
            return null;
        }, "ls-tree", "-rz", "--full-tree", revision);
        return files;
    }

    BlameRanges blame(String path) throws IOException {
        BlameRanges ranges = new BlameRanges(storage, budget);
        try {
            IncrementalBlameReader reader = new IncrementalBlameReader(options, ranges);
            run(root, input -> {
                reader.read(input);
                return null;
            }, "-c", "blame.ignoreRevsFile=", "blame", "--no-textconv", "--incremental",
                    "--encoding=UTF-8", revision, "--", path);
            ranges.prepare();
            return ranges;
        } catch (IOException | RuntimeException | Error e) {
            try {
                ranges.close();
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    private String scalar(Path directory, String... arguments) throws IOException {
        return run(directory, input -> GitRecords.capture(input, options.maxRecordBytes()), arguments);
    }

    private <T> T run(Path directory, GitCommand.OutputReader<T> reader, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of("git", "--no-pager", "--literal-pathspecs", "-C",
                directory.toAbsolutePath().toString()));
        command.addAll(List.of(arguments));
        return GitCommand.run(command, options, reader);
    }
}
