package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ReadyMarkerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void writesPidAndVersionAtomically() throws Exception {
        ReadyMarker.write(tmp.getRoot(), 1234, "2.0");
        assertEquals("1234 2.0\n", new String(Files.readAllBytes(new File(tmp.getRoot(), "ready").toPath())));
        assertFalse(new File(tmp.getRoot(), "ready.tmp").exists());
    }

    @Test public void waitsForARealStatusEndpoint() throws Exception {
        ControlServer server = new ControlServer(new Control("f", null, () -> 0.06), 0);
        try {
            assertTrue(ReadyMarker.awaitStatus(server.port(), 3000));
        } finally {
            server.close();
        }
    }

    @Test public void givesUpWhenNothingAnswers() throws Exception {
        java.net.ServerSocket s = new java.net.ServerSocket(0);
        int port = s.getLocalPort();
        s.close();
        assertFalse(ReadyMarker.awaitStatus(port, 600));
    }
}
