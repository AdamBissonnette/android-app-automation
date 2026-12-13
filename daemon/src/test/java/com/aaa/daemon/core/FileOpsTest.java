package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class FileOpsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private File file(String name, String text) throws IOException {
        File f = new File(tmp.getRoot(), name);
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test public void sha256OfKnownText() throws Exception {
        File f = file("abc", "abc");
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", FileOps.sha256(f));
        assertTrue(FileOps.verify(f, "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"));
        assertFalse(FileOps.verify(f, "00".repeat(32)));
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", FileOps.sha256(file("empty", "")));
    }

    @Test public void installBacksUpAndSwaps() throws Exception {
        File target = file("app.jar", "old"), fresh = file("app.jar.new", "new"), bak = new File(tmp.getRoot(), "app.jar.bak");
        FileOps.install(fresh, target, bak);
        assertEquals("new", read(target));
        assertEquals("old", read(bak));
        assertFalse(fresh.exists());
        assertFalse(new File(tmp.getRoot(), "app.jar.bak.tmp").exists());
    }

    @Test public void installReplacesAnOlderBackup() throws Exception {
        File target = file("app.jar", "v2"), bak = file("app.jar.bak", "v1");
        FileOps.install(file("app.jar.new", "v3"), target, bak);
        assertEquals("v3", read(target));
        assertEquals("v2", read(bak));
    }

    @Test public void installWithNothingToBackUp() throws Exception {
        File target = new File(tmp.getRoot(), "app.jar"), bak = new File(tmp.getRoot(), "app.jar.bak");
        FileOps.install(file("app.jar.new", "first"), target, bak);
        assertEquals("first", read(target));
        assertFalse(bak.exists());
    }

    @Test public void rollbackPutsTheBackupBackAndKeepsIt() throws Exception {
        File target = file("app.jar", "old"), fresh = file("app.jar.new", "new"), bak = new File(tmp.getRoot(), "app.jar.bak");
        FileOps.install(fresh, target, bak);
        FileOps.rollback(target, bak);
        assertEquals("old", read(target));
        assertEquals("old", read(bak));
        assertFalse(new File(tmp.getRoot(), "app.jar.rollback").exists());
    }

    @Test public void rollbackWithoutABackupSaysSo() throws Exception {
        File target = file("app.jar", "x");
        try {
            FileOps.rollback(target, new File(tmp.getRoot(), "app.jar.bak"));
            fail();
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("no backup"));
        }
        assertEquals("x", read(target));
    }
}
