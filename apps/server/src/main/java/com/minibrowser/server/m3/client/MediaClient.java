package com.minibrowser.server.m3.client;
// 存证帧 / 回放帧的对象 key 是永久的，但 GET /media/{key} 的地址只有约 300 秒且不可续期，过期后只能调本接口拿一条新地址。
public interface MediaClient { String reSign(String projectId, String bearerToken, String key); }
