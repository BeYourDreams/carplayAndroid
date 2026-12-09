# CarPlayAndroid 车机投屏（参考 CarPlay 连接思路）

两端独立 APK：
- `receiver/`：车机接收端，**Android 4.0 (API 14)** 可装。监听 TCP `:5000`，解码 MJPEG 显示；UDP `:5001` 广播发现信标。
- `sender/`：手机投屏端（Android 5.0+）。自动发现车机并一键连接，自绘桌面/虚拟屏画面 JPEG over TCP 推流。

## 连接方式
- **WiFi**：手机与车机同一 WiFi/热点。
- **有线(USB)**：启用手机“USB 网络共享/USB tethering”（或车机侧共享网络），两端走同一局域网，协议不变；发送端会自动发现车机。
<!-- ponytail: USB tethering 复用现成 IP 网络，零协议改动；天花板是部分车机不支持 rndis。升级路径 USB AOA Accessory 模式直连。 -->

## 自动发现
接收端每 2s 在 UDP `5001` 广播 `CARCAST|设备名|IP|TCP端口`（含各网卡广播地址，覆盖 USB tethering 子网）。发送端监听并列出设备，点选即填入地址。

## 协议
TCP，默认端口 `5000`。每帧：`4 字节大端长度 + JPEG 字节`。

## 性能优化
- 虚拟屏尺寸：固定 16:9 横屏（车机比例），长边取“分辨率”预设（480–1280），宽度按 32 对齐 → RGBA 无行 padding，可直接拷进复用的 `Bitmap`；DPI 随分辨率缩放，布局恒约 720dp 宽，降分辨率不会让高德/导航 UI 变小。
- 帧率：发送端“帧率上限”15/30/60 → `minInterval=1000/fps`；空闲 1s 无新画面自动退避到 ~2fps 省 CPU/带宽/发热；仍用 `acquireLatestImage()` 丢积压帧。
- 发送端：复用抓取 `Bitmap` 与 JPEG 输出缓冲（无 per-frame 分配/GC）；分辨率/画质/帧率上限记忆在 SharedPreferences。
- 接收端：复用解码缓冲；`RGB_565` 解码；TCP 收发缓冲 256KB；`TCP_NODELAY`。
<!-- ponytail: MJPEG 一行解码(BitmapFactory)，天花板是带宽/帧率；升级路径 H.264 + MediaCodec(API 16+) 硬编硬解。 -->

## 使用
1. 车机安装并打开 `receiver`，显示本机 `IP:5000`。
2. 手机安装并打开 `sender`，等待自动发现后自动连接并启动“桌面投屏”（车机显示自绘桌面，点应用在后台虚拟屏运行，不占手机）。
3. 停止点“断开”。

## 构建
两个目录各自是独立 Android Gradle 工程，用 Android Studio 打开对应目录直接构建。

- receiver: `minSdk 14`, `targetSdk 28`, 无第三方依赖
- sender: `minSdk 21`, `targetSdk 34`, 无第三方依赖


## 车机控制手机（反向控制协议）
同一条 TCP 连接双向复用帧：
`[1 byte type][4 bytes big-endian length][payload]`
- `0x01` VIDEO（手机→车机）：payload = JPEG
- `0x02` CTRL（车机→手机）：payload = UTF-8 命令
- `0x03` META（手机→车机）：payload = UTF-8 JSON（音乐/导航状态）

CTRL 命令：
- `TOUCH|DOWN|x|y` / `TOUCH|MOVE|x|y` / `TOUCH|UP|x|y`（x,y 归一化 0..10000，相对画面）；MOVE 在车机侧 ~60Hz 合并，发送端合成 tap/swipe 手势（可拖动地图）
- `KEY|BACK|DOWN` / `KEY|BACK|UP`（车机返回键转发；应用内返回自绘桌面）
- `KEY|MEDIA_*|DOWN/UP`（媒体控制）
- `NAV|LAUNCH` / `NAV|ZOOM_IN` / `NAV|ZOOM_OUT` / `NAV|OVERVIEW`（导航启动/缩放，需无障碍服务）
- `QUALITY|n`、`PAUSE` / `RESUME`、`PING` / `PONG`

车机端：触摸投屏画面即发送 TOUCH；返回键发送 KEY|BACK。  
手机端：需在系统“无障碍”中开启 **CarPlayAndroid Sender** 服务才允许注入触摸/按键（不启用也可正常投屏观看）。

## 常驻与省电
- 车机端：开机自启（BOOT_COMPLETED），前台常驻服务 + START_STICKY 保活；无连接时仅阻塞监听 TCP + 每 2s 发送一次 UDP 信标（CPU 占用极低）。
- 手机端：仅在投屏时启前台服务；未投屏不常驻后台（省电）。发现/连接在前台界面完成。

## 界面
- 车机端：横屏深色车机互联布局（状态卡片 + 连接徽标 + 全屏投屏 + 适配按钮）。
- 手机端：设备自动发现列表 + 一键连接 + 画质/分辨率设置。

## 自动更新
- 启动时自动检查 GitHub Releases 最新版本（静默）；发现新版本弹窗提示，确认后跳转浏览器下载安装对应 APK。
- 手机端“检查更新”按钮手动检查；车机端长按右上角“适配”按钮手动检查。

## Release
推送 `v*` tag 自动构建并发布 APK 到 GitHub Release（见 `.github/workflows/release.yml`）。
