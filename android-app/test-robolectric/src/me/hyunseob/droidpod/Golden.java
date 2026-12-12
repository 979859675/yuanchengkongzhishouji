package me.hyunseob.droidpod;

import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;

/**
 * Compares what the code does now with what it did when the file was
 * recorded. The recorded files are in android-app/test-robolectric/golden.
 *
 * A test that fails here means the behaviour changed. If the change is the
 * point, record the files again with GOLDEN_UPDATE=1 and read the diff;
 * otherwise the code is wrong, not the file.
 */
final class Golden {
    private Golden() {}

    static void check(String name, String actual) {
        File file = new File(System.getProperty("golden.dir", "golden"), name + ".txt");
        try {
            if (Boolean.getBoolean("golden.update")) {
                file.getParentFile().mkdirs();
                Files.write(file.toPath(), actual.getBytes(StandardCharsets.UTF_8));
                return;
            }
            String recorded = file.exists()
                    ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8) : null;
            if (actual.equals(recorded)) return;

            // The whole output goes to the log, so a run without the files (CI) can be read back.
            PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
            out.println("===== golden " + name + " sha256=" + sha256(actual) + " =====");
            out.print(actual);
            out.println("===== end " + name + " =====");
            fail(recorded == null
                    ? "Nothing is recorded for " + name + " (" + file + ")."
                    : name + " differs from the recorded output. " + firstDifference(recorded, actual));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String firstDifference(String recorded, String actual) {
        String[] a = recorded.split("\n", -1);
        String[] b = actual.split("\n", -1);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            String was = i < a.length ? a[i] : "(end)";
            String is = i < b.length ? b[i] : "(end)";
            if (!was.equals(is)) return "First difference, line " + (i + 1) + ":\n  recorded: " + was + "\n  now:      " + is;
        }
        return "";
    }

    private static String sha256(String s) {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return "?";
        }
    }
}
