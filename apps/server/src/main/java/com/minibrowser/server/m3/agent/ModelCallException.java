package com.minibrowser.server.m3.agent;
public class ModelCallException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final Integer httpStatus;
    public ModelCallException(String message) { this(message, null, null); }
    public ModelCallException(String message, Throwable cause) { this(message, null, cause); }
    public ModelCallException(String message, Integer httpStatus, Throwable cause) {
        super(message, cause);
        this.httpStatus = httpStatus;
    }
    public Integer getHttpStatus() { return httpStatus; }
}
