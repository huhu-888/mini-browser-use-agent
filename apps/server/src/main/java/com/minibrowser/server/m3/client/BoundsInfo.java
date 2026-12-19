package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 节点在视口中的包围盒（像素）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BoundsInfo(int x, int y, int width, int height) {
}
