package com.minibrowser.server.m3.agent;
public class ModelThrottledException extends ModelCallException {
    private static final long serialVersionUID = 1L;
    public ModelThrottledException(String message) { super(message, 429, null); }
    public ModelThrottledException(String message, Throwable cause) { super(message, 429, cause); }
}
