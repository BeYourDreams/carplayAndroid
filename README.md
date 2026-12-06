# CarCast 车机投屏（参考 CarPlay 连接思路）

两端独立 APK：
- `receiver/`：车机接收端，**Android 4.0 (API 14)** 可装。监听 TCP `:5000`，解码 MJPEG 显示。
- `sender/`：手机投屏端（Android 5.0+）。通过 MediaProjection 截屏，JPEG over TCP 推流。

## 为什么是 MJPEG
<!-- ponytail: MJPEG 一行解码(BitmapFactory)，天花板是带宽/帧率；升级路径 H.264 + MediaCodec(API 16+) / WebRTC。 -->
车机端 API 14 无 MediaCodec，MJPEG 用系统 `BitmapFactory` 就能解，依赖为零。

## 协议
TCP，默认端口 `5000`。每帧：`4 字节大端长度 + JPEG 字节`。发送端按“忙则丢帧”策略保实时。

## 使用
1. 车机安装并打开 `receiver`，屏幕显示本机 `IP:5000`（同一 WiFi/手机热点）。
2. 手机安装并打开 `sender`，输入车机显示的地址，点“开始投屏”，授予录屏权限。
3. 手机画面实时出现在车机；点“停止投屏”断开。

## 构建
两个目录各自是独立 Android Gradle 工程，用 Android Studio 打开对应目录直接构建即可。

- receiver: `minSdk 14`, `targetSdk 14`, 无第三方依赖
- sender: `minSdk 21`, `targetSdk 34`, 无第三方依赖

## CarPlay 对照 / 可升级点
- CarPlay 支持 USB / 无线传输；本实现用 WiFi TCP（最简可跑）。升级路径：USB AOA/Accessory 或 USB tethering + 同协议。
- CarPlay 做的是认证会话+H.264投射；本实现做的是裸 MJPEG 镜像（无配对/无加密）。升级路径：配对码 + TLS/DTLS。
- 发送端固定最大边 960px、默认 JPEG 质量 60，可在 UI 调质量。
