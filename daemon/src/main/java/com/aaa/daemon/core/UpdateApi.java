package com.aaa.daemon.core;

import java.util.Map;

/** What the web page and /update endpoints need from the updater. */
public interface UpdateApi {
    /** True when updateUrl is set. */
    boolean configured();

    Map<String, Object> status();

    /** Asks the server what is current; never installs. */
    Map<String, Object> check();

    /** Starts an update in the background when one is available (or always, with force). */
    Map<String, Object> start(boolean force);
}
