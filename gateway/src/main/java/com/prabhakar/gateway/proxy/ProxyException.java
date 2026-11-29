package com.prabhakar.gateway.proxy;

/** A failure the gateway itself reports to the client (502, 503, 504, 413...), as opposed to a backend's own error. */
public class ProxyException extends RuntimeException {

    private final int status;

    public ProxyException(int status, String message) {
        super(message);
        this.status = status;
    }

    public ProxyException(int status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
