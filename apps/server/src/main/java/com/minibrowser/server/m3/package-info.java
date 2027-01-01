// 边界：任务事件流只追加不修改，时间戳用服务器 UTC 毫秒； 不直接写其他 m* 包的数据，跨模块走 packages/contracts 单一真源。
package com.minibrowser.server.m3;
