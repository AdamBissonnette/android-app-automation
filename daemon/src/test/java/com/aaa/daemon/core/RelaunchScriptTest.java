package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Runs the generated script with the system sh and a fake daemon whose behaviour is chosen by the text of its "jar". */
public class RelaunchScriptTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private long readyPid = -1;

    // good: report ready and stay up. bad: exit at once. hang: stay up and never report.
    private static final String FAKE = String.join("\n",
        "#!/bin/sh",
        "read mode < \"$CLASSPATH\"",
        "DIR=$(dirname \"$CLASSPATH\")",
        "echo \"started $mode\" >> \"$DIR/fake.log\"",
        "case \"$mode\" in",
        "  good) echo \"$$ fake\" > \"$DIR/ready.tmp\"; mv \"$DIR/ready.tmp\" \"$DIR/ready\"; exec sleep 60 ;;",
        "  bad) exit 1 ;;",
        "  hang) exec sleep 60 ;;",
        "esac",
        "");

    private File dir;

    private File write(String name, String text) throws IOException {
        File f = new File(dir, name);
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return f;
    }

    private String read(String name) throws IOException {
        return new String(Files.readAllBytes(new File(dir, name).toPath()), StandardCharsets.UTF_8).trim();
    }

    /** Runs the script to the end and returns its exit code. */
    private int run(String jarText, String bakText, File config, int wait) throws Exception {
        dir = tmp.newFolder();
        File jar = write("aaa-daemon.jar", jarText + "\n");
        if (bakText != null) write("aaa-daemon.jar.bak", bakText + "\n");
        File fake = write("fake.sh", FAKE);
        Process sleeper = new ProcessBuilder("sleep", "1").start(); // the "old daemon", still exiting
        String launch = RelaunchScript.command(Arrays.asList("sh", fake.getPath(), "--mode", "it's"));
        File script = write("relaunch.sh", RelaunchScript.build(dir, jar, config, sleeper.pid(), launch, wait, "9.9"));
        long t0 = System.nanoTime();
        Process p = new ProcessBuilder("sh", script.getPath()).redirectErrorStream(true).start();
        assertTrue("script did not finish", p.waitFor(60, TimeUnit.SECONDS));
        assertTrue("it waited for the old process to exit", (System.nanoTime() - t0) / 1e9 > 0.5);
        File ready = new File(dir, "ready");
        if (ready.exists()) readyPid = Long.parseLong(read("ready").split(" ")[0]);
        return p.exitValue();
    }

    @After public void killFake() throws Exception {
        if (readyPid > 0) new ProcessBuilder("kill", Long.toString(readyPid)).start().waitFor();
    }

    @Test public void startsTheNewJarAndRecordsSuccess() throws Exception {
        assertEquals(0, run("good", "bad", null, 10));
        assertTrue(read("update-result").contains("ok: now running 9.9"));
        assertEquals("good", read("aaa-daemon.jar"));
        assertEquals("started good", read("fake.log"));
        assertFalse(new File(dir, "aaa-daemon.jar.failed").exists());
        assertTrue(read("daemon.log").contains("update: ok"));
    }

    @Test public void rollsBackWhenTheNewJarExitsAtOnce() throws Exception {
        assertEquals(1, run("bad", "good", null, 10));
        assertTrue(read("update-result"), read("update-result").contains("rolled back to the previous version (the new version exited at once); it is running"));
        assertEquals("good", read("aaa-daemon.jar"));
        assertEquals("bad", read("aaa-daemon.jar.failed"));
        assertEquals("good", read("aaa-daemon.jar.bak"));
        assertEquals("started bad\nstarted good", read("fake.log"));
    }

    @Test public void rollsBackWhenTheNewJarNeverReportsReady() throws Exception {
        assertEquals(1, run("hang", "good", null, 2));
        assertTrue(read("update-result"), read("update-result").contains("did not report ready in 2 s"));
        assertEquals("good", read("aaa-daemon.jar"));
        assertEquals("started hang\nstarted good", read("fake.log"));
    }

    @Test public void reportsWhenTheBackupDoesNotStartEither() throws Exception {
        assertEquals(2, run("bad", "bad", null, 10));
        assertTrue(read("update-result").contains("previous version did not start either"));
    }

    @Test public void failsPlainlyWithoutABackup() throws Exception {
        assertEquals(3, run("bad", null, null, 10));
        assertTrue(read("update-result").contains("no backup to go back to"));
    }

    @Test public void rollbackAlsoRestoresAReplacedConfig() throws Exception {
        dir = tmp.newFolder();
        File jar = write("aaa-daemon.jar", "bad\n");
        write("aaa-daemon.jar.bak", "good\n");
        File cfg = write("config.json", "new config");
        write("config.json.bak", "old config");
        File fake = write("fake.sh", FAKE);
        Process sleeper = new ProcessBuilder("sleep", "1").start();
        String launch = RelaunchScript.command(Arrays.asList("sh", fake.getPath()));
        File script = write("relaunch.sh", RelaunchScript.build(dir, jar, cfg, sleeper.pid(), launch, 5, "9.9"));
        Process p = new ProcessBuilder("sh", script.getPath()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        assertEquals(1, p.exitValue());
        if (new File(dir, "ready").exists()) readyPid = Long.parseLong(read("ready").split(" ")[0]);
        assertEquals("old config", read("config.json"));
        assertEquals("good", read("aaa-daemon.jar"));
    }

    @Test public void quotingSurvivesAwkwardWords() {
        assertEquals("'a' 'it'\\''s' 'b c'", RelaunchScript.command(Arrays.asList("a", "it's", "b c")));
    }
}
