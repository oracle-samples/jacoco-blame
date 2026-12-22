/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
package oracle.jacocoblame;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/** Synthetic child process: output is generated at runtime without shell commands or saved fixtures. */
public final class GitProcessFixture {
    private GitProcessFixture() {}

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        int bytes = args.length > 1 ? Integer.parseInt(args[1]) : 0;
        switch (mode) {
            case "stdout" -> write(System.out, bytes, 'O');
            case "stderr" -> write(System.err, bytes, 'E');
            case "both" -> {
                for (int i = 0; i < bytes; i += 4096) {
                    int count = Math.min(4096, bytes - i);
                    write(System.out, count, 'O');
                    write(System.err, count, 'E');
                }
            }
            case "error" -> {
                write(System.err, bytes, 'E');
                System.err.print("tail-marker");
                System.exit(7);
            }
            case "hang", "descendant", "orphan" -> {
                System.out.println(ProcessHandle.current().pid());
                if (!mode.equals("hang")) {
                    ProcessBuilder childBuilder = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp",
                            System.getProperty("java.class.path"), GitProcessFixture.class.getName(), "sleep");
                    if (mode.equals("orphan")) {
                        childBuilder.inheritIO();
                    }
                    Process child = childBuilder.start();
                    System.out.println(child.pid());
                }
                System.out.flush();
                if (!mode.equals("orphan")) {
                    Thread.sleep(60_000);
                }
            }
            case "sleep" -> Thread.sleep(60_000);
            default -> throw new IllegalArgumentException("Unknown fixture mode: " + mode);
        }
    }

    private static void write(OutputStream output, int count, int value) throws IOException {
        byte[] chunk = new byte[4096];
        Arrays.fill(chunk, (byte) value);
        while (count > 0) {
            int written = Math.min(count, chunk.length);
            output.write(chunk, 0, written);
            count -= written;
        }
        output.flush();
    }
}
