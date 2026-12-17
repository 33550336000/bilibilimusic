# ADB 调试桥是 manifest 注册的 ContentProvider，保留入口类避免 release 混淆/裁剪。
-keep class com.tilixibiesi.debug.DebugBridgeProvider { *; }
