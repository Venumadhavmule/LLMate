package com.llmate.store;

/** The shared store could not answer (connection, timeout, open breaker). Callers fall back to local state. */
public class SharedStoreException extends RuntimeException {
    private final boolean breakerOpen;

    public SharedStoreException(String message, Throwable cause) {
        super(message, cause);
        this.breakerOpen = false;
    }

    public SharedStoreException(String message, boolean breakerOpen) {
        super(message);
        this.breakerOpen = breakerOpen;
    }

    /** True when the call was refused without reaching the backend because the breaker is open. */
    public boolean breakerOpen() {
        return breakerOpen;
    }
}
