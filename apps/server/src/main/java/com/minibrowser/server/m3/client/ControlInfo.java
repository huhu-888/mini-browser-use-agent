package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true) public record ControlInfo(String holder, Integer version, Long changedAt) {}
