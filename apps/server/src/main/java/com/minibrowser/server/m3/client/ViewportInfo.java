package com.minibrowser.server.m3.client;

/**
 * 视口尺寸（像素），用于创建会话时下发以及观测结果返回。
 */
public record ViewportInfo(int width, int height) {
}
