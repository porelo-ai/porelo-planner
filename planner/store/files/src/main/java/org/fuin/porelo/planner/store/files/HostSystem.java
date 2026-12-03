package org.fuin.porelo.planner.store.files;

/** What the planner knows of the system it runs on, told in one place for every reader. */
public final class HostSystem {

    /** Whether this is Linux, WSL included; the one system the readers support. */
    public static final boolean LINUX = "Linux".equals(System.getProperty("os.name"));

    private HostSystem() {}
}
