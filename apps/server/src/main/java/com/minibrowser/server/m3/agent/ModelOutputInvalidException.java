package com.minibrowser.server.m3.agent;
public class ModelOutputInvalidException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public ModelOutputInvalidException(String message) { super(message); }
    public ModelOutputInvalidException(String message, Throwable cause) { super(message, cause); }
}
