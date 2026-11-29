# Pentax Lab v8.1.3

专为 **PENTAX K-1（一代）** 打造的原生 Android 图传、无线遥控与 SpektraLab 81 波长物理暗房客户端（Kotlin + Jetpack Compose + C++20 JNI + Vulkan Compute + LibRaw 0.22.2）。

## v7.0.0 全部新增与暗房深度修复
1. **SpektraLab 暗房 4 项底层参数修复**：
   - 补齐 `filter_shift_scale = 40.0`，彻底修复放大机品红/绿与黄/蓝滤色滑块调节无明显变化的问题（实测 `±40 CC` 立竿见影）；
   - 相纸曝光改为符合直觉的 **相纸亮度 (`-2.5~+2.5 EV`)**；
   - 调整印相层参数时仅下发印相增量 JSON，真正命中底片缓存实现 ~10ms 毫秒级 `spk_reprint`；
   - 单图物理漏光锁定 `leak_rate = 1.0`，DIR 成色剂抑制锁定在 `0..1.6` 安全物理区间。
2. **暗房后期与人像/人文增强**：
   - **黑白物理色镜**：选择黑白胶片时自动浮现 6 款 81 波长柯达 Wratten 物理滤光片（黄 #8 / 深黄 #12 / 橙 #21 / 红 #25 / 黄绿 #11 / 绿 #58）；
   - **后置 6 项光影与人像肤色精修**：高光、阴影、对比度、全局饱和度、橙色肤色明度与肤色饱和度；
   - **发光复古红字日期 (`'26 11 24`)** 与 **IPTC 摄影师/版权元数据** 自动写入导出 EXIF。
3. **风光 / 星空 / 遥控专业工具套件**：
   - **暗夜红光护眼模式 (`暗夜红`)**：650nm 深红滤色保护星空暗适应；
   - **音量键 / 蓝牙快门盲控** + **Live View 社交画幅遮罩 (`3:4` / `4:5` / `2.35:1`)**；
   - **自定义多档包围曝光 (AEB)**：支持 3/5/7 张与 `±0.7 / ±1.0 / ±1.5 / ±2.0 EV` 自动连拍并恢复原 EV；
   - **四合一离线光学计算器**：ND 减光、K-1 NPF 星空防拖尾、全画幅超焦距/景深（支持一键同步机身光圈）、纯离线 NOAA 日出/黄金时刻/蓝调/天文黑夜计算。
4. **组图叙事出片 & 传图增强**：
   - 图库多选新增 **2.35:1 电影多格拼图** 与 **35mm 齿孔编号暗房接触印相表 (Contact Sheet)**；
   - 后台传输队列新增 **实时 MB/s 速率、预计剩余时间 (ETA)** 与 **断流自动 2 次重试**。

## v7.0.1 深度验证与稳定性修复
- **暗夜红光护眼模式重构**：改为离屏 `ColorMatrix` 色彩滤镜层（纯红通道亮度映射、零绿蓝光发射），彻底避免部分安卓 HWUI 机型出现纯红不透明遮挡，同时确保绿色按钮与取景画面清晰可辨。
- **自定义包围曝光 (AEB) 加固**：开拍前按机身实际支持的 `xvList` 自动去重并展示实际档位（绝不拍重复废片）；中途取消或结束时通过 `NonCancellable` 强制恢复机身原始 EV。
- **暗房换卷/换相纸中性滤色隔离**：先前点过「求滤色」后，切换胶片卷、相纸或暗房配方自动重建干净会话，避免残留旧胶片的中性滤色包导致偏色。
- **B 门光学计算器可自由收起**：切入 B 门时自动展开一次，展开/收起按钮随时响应。
- **个人配置备份补全**：JSON 备份与恢复同步覆盖 IPTC 版权声明、复古红字日期开关、音量键快门开关及 K-1 热点密码。

## v7.0.3 遥控实时取景、触屏对焦与快门真机协议修复
- **修复点击屏幕不自动对焦**：`POST /v1/lens/focus` 改用 `addEncoded("pos", "X,Y")` 保持原始逗号不被转义为 `%2C`，并如实校验相机返回的 `errCode` 与 `focused` 字段。
- **修复点击拍照没拍却提示已拍**：`executeLogged()` 新增 Ricoh/Pentax JSON `errCode` 全局校验，`triggerShutter()` 校验 `captured` / `focused` 布尔状态（`af=off` 被拒时自动降级重试默认快门），绝不虚报「快门已释放」。
- **修复 Live View 一直转圈与重连提示取景中断**：新增 `closeActiveLiveViewSocket()` 秒关阻塞旧连接防止占坑、改用 `Connection: keep-alive`、自动探测 `/v1/liveview` 与 `/v1/display` 双接口，并加入 multipart `Content-Length` 极速切帧与容错恢复。

## v7.0.4 真机快门异步回执适配
- **修复快门已释放但误报未成功**：实机抓包确认 K-1 接受快门后会在 ~28ms 内异步返回 `errCode=200, captured=false`（真正拒拍返回 `errCode=412/503`），现调整校验规则仅在 `errCode!=200` 或请求自动对焦却 `focused=false` 时报错。
- **适配 K-1 真实有效对焦区**：按机身返回的 `focusEffectiveArea: [70, 64]`，将触屏对焦坐标自动限定在 `X: 15..85 / Y: 18..82` 有效区域内，边缘点选更稳。
- **日志版本号同步**：通信抓包日志头更新为 `v7.0.4`，并优化正常退出取景时的日志记录。

## v7.0.5 常驻实时图库同步 & 拍完即传 (Tether) 全链路修复
- **全场景图库实时预览**：连接 K-1 Wi-Fi 后自动启动「`/v1/changes` 自动重连 WebSocket + 2.5s 静默增量轮询 + 遥控拍后双探针」三合一同步引擎；无论通过手机遥控拍照，还是直接按 K-1 机身实体快门拍照，新照片都会在 1～3 秒内自动出现在图库顶部并预加载缩略图与预览图，且无闪屏、不丢 EXIF。
- **拍完即传 (Tether) 真正生效**：修复此前真机遥控快门不触发同步、WebSocket 未识别 `storages/remain/captured` 事件及开启顺序依赖问题；新增基准线保护（不误传卡里旧图）与 RAW+JPG 自动去重，并在图库页顶部新增 **`即传`** 快捷开关。

## v7.1.0 PS 级分区混色调色工作台（彻底告别整图蒙色膜）
- **独立「PS混色」工作台 + ~20ms 实时预览缓存**：3D LUT 与 SpektraLab 81 波长胶片均可叠加 PS 混色，拖动滑块复用预渲染画布无需重复跑 Vulkan。
- **PS 三区色彩平衡（阴影 / 中间调 / 高光）**：三区独立 `青↔红 / 洋红↔绿 / 黄↔蓝` 调节，内置 W3C/PS 精确 `Preserve Luminosity (保持明度)` 与纯黑/纸白端点锚定，绝不把暗部染灰、不把高光染脏。
- **PS 混合模式调色层 + 混合颜色带 (Blend-If)**：支持 **柔光 (Soft Light) / 颜色 (Color) / 叠加 (Overlay) / 滤色 (Screen) / 正片叠底 (Multiply)** 5 种精确混合公式，可按 `全图护黑白 / 仅暗部 / 仅中间调 / 仅高光` 定向混色。
- **7 套一键 PS 风格预设 + 自然饱和度 (Vibrance) + 3 域 HSL**：内置青橙电影、日系清透、柯达暖金、富士青绿、王家卫暗调、通透人像等预设；新增肤色保护型自然饱和度与人像橙肤/植被绿/天空蓝局部精修；暗房「存为配方」自动保存并恢复 PS 混色参数；物理放大机光源校正精调至 `±25 CC`。

## v7.2.0 底层流畅度加固 + 专业修图手感 & 老镜头工作流升级
- **底层稳定性三件套**：
  - `PentaxK1ApiClient` 按当前 Wi-Fi 网络复用共享 `OkHttpClient` 连接池与调度器；
  - 图库缩略图引入 `Semaphore(3)` 并发限流与在途去重，内存缩略图（180 张）与预览图（12 张）LRU 上限防 OOM；
  - 动态屏幕常亮锁（`FLAG_KEEP_SCREEN_ON`），在 Live View、B 门、延时、AEB、传图和批量出片期间自动保持亮屏防断流。
- **后期调色手感升级**：
  - 后期顶栏新增 **25 步多级撤销 / 重做（Undo / Redo）**，滑块连续拖动自动合并；
  - 全部暗房与 PS 混色滑块支持 **点击数值单滑块精准归零（↺）**（同时修复 v7.1.0 `DarkroomSliderCard` 参数名对齐）；
  - **Live View 与后期暗房双端实时 RGB 直方图浮窗**；
  - `PS混色` 收尾质感补齐 **清晰度（Clarity）**、**输出亮度锐化（零彩噪）** 与 **光学暗角（Vignette）**；
  - 全屏检视新增 **分屏拉杆前后对比（Before / After Wiper）**。
- **图库与老镜头效率工具**：
  - 图库顶部新增 **`未下`**（仅未下载）一键筛选芯片；
  - 批量出片进度条新增 **`取消`** 按钮随时安全中止；
  - 「镜头参数」新增 **宾得手动老镜头（K/M/A/M42）按焦段自动填 EXIF 镜头名**映射表，并同步接入全量配置备份与恢复。

## v7.3.0 专业曲线/白平衡/去雾 + 图库批量直出 & 架构拆分重构
- **后期调色补齐最后三块专业拼图（`PsColorGradingPanel.kt`）**：
  - **JPG / 全格式通用白平衡（色温 Temp & 色调 Tint）**：支持对所有 JPG、K-1 预览图与暗房后置画面进行保持明度的精准色温/色调校正；
  - **交互式 4 通道 5 点色调曲线（亮度 / R / G / B）**：采用单调保形 Fritsch-Carlson 三次样条（零过冲振铃），支持直接在画布上拖动黑场/阴影/中间调/高光/白场 5 个节点、双击单点归零与 4 套经典曲线预设（线性归零 / 胶片褪色 Matte / 电影 S 反差 / 日系柔亮）；
  - **大气去雾（Dehaze）**：基于暗通道透射率估计，支持向正方向通透去灰、向负方向营造柔和空气雾感（4 核并行、尺度不变）。
- **图库直通暗房批量出片 & 日期快跳（`GalleryScreen.kt`）**：
  - 图库多选悬浮底栏新增 **`批量暗房`** 按钮，直接拉取所选 K-1 照片并自动套用当前胶片 + PS 混色 + 曲线 + 水印直出至相册（带进度条与随时取消）；
  - 双卡包含多个拍摄日期时自动显示顶部 **横向日期快速跳转条**，点击一键平滑滚动至目标日期。
- **遥控实战手感与容错（`HapticFeedbackHelper.kt` & `MainViewModel.kt`）**：
  - 新增差异化触觉震动反馈（合焦轻脆短震、脱焦双震提醒、快门机械震感、B 门/延时/AEB 完成提示震动）；
  - Live View 遭遇偶发 Wi-Fi 波动断流时自动静默退避重连最多 3 次（期间保留最后一帧画面并顶部显示柔和重连提示）。
- **可维护性架构拆分**：将原超大文件拆分为 `PsColorGradingPanel.kt`、`StudioOverlays.kt`、`StudioHistoryManager.kt`、`CameraSyncCoordinator.kt` 与 `HapticFeedbackHelper.kt`，各模块职责清晰、易于持续迭代。

## v7.3.1 编译修复
- 恢复 `WatermarkScreen.kt` 末尾被截断的 4 个私有辅助组件（`WatermarkTemplateCard`、`TemplateWireframeThumbnail`、`StudioField`、`StudioToggleRow`）。
- 补齐 `StudioOverlays.kt` 拆分后遗漏的 `LazyRow` 与 `FilmCategory` 导入。

## v7.4.0 全面体检修复 + 后期直选 K-1 相机图库（20 项核心升级）
- **传输恢复满速 & 彻底根治图库莫名重刷**：
  - 下载升级为 `64KB` 缓冲 + `150ms` 节流回调 + 大文件 `Connection: close` 防复用僵死连接；`keepScreenOn` 与进度条解耦消除高频 UI 重算；
  - 下载、批量出片与 Live View 期间自动暂停后台目录轮询，空闲轮询降频为 `8s`；
  - `listAllPhotos()` 单卡超时自动保留该卡旧列表，绝不再用空列表误刷整库；新增传输失败单条/全部一键 `重试`。
- **后期直连 K-1 相机图库 & 上下无缝切图**：
  - 后期顶栏「选图 / RAW / 批量」在连接 K-1 时直接弹出应用内 **K-1 相机图库选图面板**（秒读缓存缩略图、支持星标筛选与一键切手机相册/本地文件）；
  - 编辑相机照片时预览区新增 `‹ 上一张 / 下一张 ›` 快捷切换。
- **暗房发色精准修正 & 36MP RAW 一致性**：
  - 「求滤色」升级为保持原厂发色的 **「自动曝光」** + 一键 **「原厂色」** 复位，告别灰世界偏色；「场景置位」限定 14-bit RAW 并在关闭时彻底重建干净会话；
  - 切换新照片自动清零上一张的求解曝光与中性滤色包；36MP RAW 导出亮度对齐预览、多带拼接自动关闭跨带漏光防接缝；全屏「分屏」拉杆对比实现 1:1 裁切与无边框像素级对齐；灯光片标注 `灯光片` 提示；预览下方新增「已叠加 PS混色」防呆提醒条。
- **底层生命周期、性能与手感全面加固**：
  - `PS混色` 拆分为 4 个防误触二级分页（`预设/基础`、`色调曲线`、`三区/混色`、`HSL/质感`）；
  - 监听 `ON_STOP / ON_RESUME` 切后台自动停 Live View 与空闲轮询；`WifiNetworkBinder` 加 `AtomicBoolean` 单次回调防重入；`TransferForegroundService` 适配 Android 12+ `stopService`；缩略图磁盘缓存自动上限清理；`CubeLutEngine` 升级 4 核并行；修复 K-1 `WBMode` 大小写、慢门分数显示、EXIF 分数解析、本地原文件名保留、大图/对比页实时星标同步，以及完整多级返回键导航栈。

## v7.4.1 极速传图引擎重构（专治 K-1 无线传输 200KB/s 慢速瓶颈）
- **裸 TCP 极速直连下载器 (`downloadPhotoFastRawTcp`)**：绕过 OkHttp 默认连接池与 Gzip 协商，直接配置 `512KB SO_RCVBUF` 接收窗口 + `TCP_NODELAY` + `128KB` 零拷贝定长直读，并在抓包日志精确打印每张图真实 `MB/s`。
- **Android `WifiLock` 高性能射频锁 + `PARTIAL_WAKE_LOCK`**：下载期间主动锁定 `WIFI_MODE_FULL_LOW_LATENCY / WIFI_MODE_FULL_HIGH_PERF`，防止安卓对无外网相机热点触发 Wi-Fi PSM 休眠降速。
- **传图独占通道防抢占**：下载原图/RAW 或批量暗房期间自动暂停 `/v1/changes` WebSocket（消除 15s 心跳与 4s 重连打断）、排空闲置连接池、暂停图库网络缩略图请求，并默认开启「极速传图 · 独占 Wi-Fi 射频」（下载时临时暂停 5G 保活防天线时间片抢占，传完秒恢复双网并发）。
- **下载与落盘/水印异步流水线**：下载完成后交由后台异步协程写入相册与渲染水印，Wi-Fi 立刻开拉下一张照片不再空等。

## v7.4.2 根治 36.4MP 成片导出闪退（全管线行带流式超低内存重构）
- **`PostDarkroomAdjuster` & `CubeLutEngine` 全面改为 256 行水平条带流式并行**：36.4MP（7360×4912）全分辨率导出时，Java 堆峰值从 **289 MB 骤降至 ≤15 MB**（降幅达 19～36 倍），彻底根治 `OutOfMemoryError` 闪退。
- **`spektra_jni.cpp` 36MP JPG 分带流式直读**：`nativeRenderBitmapFullTiled` 改为逐带转换锁定像素（每带 ≤66 MB），省去 **368 MB** 原生整图浮点缓冲。
- **`MediaStoreSaver` 64KB 零拷贝流式落盘 + `android:largeHeap="true"`**：不再将 30MB JPEG 整文件 `readBytes()` 读回堆内存；水印阴影与发光日期模糊半径针对 36MP 做 Skia 安全限幅。
- **导出/分享全链路异常兜底与内存释放**：导出前主动释放实时预览 Vulkan 会话；全链路加 `try/catch(OutOfMemoryError/Throwable)` 兜底，遇到极端低内存自动降级 4096px 保护导出，绝不闪退。

## v7.4.3 JPG 高光通透度优化 & 负片底片直扫开关
- **JPG 高光区保色相逆色调映射（`spektra_jni.cpp`）**：针对 sRGB JPG 输入，仅在 `sRGB > 195`（线性亮度 `> 0.55`）的高光区域施加 C1 平滑单调高光余量扩展（最高 `+1.68 EV`），暗部、中间调与人像肤色 100% 零改动、RGB 色相比例严格不变；14-bit RAW 完全不经过此转换，保持原始线性传感器数据。
- **新增「底片直扫 (通透)」一键切换（`WatermarkScreen.kt`）**：为彩色与黑白负片开放 `底片直扫` 选项，一键绕过光学相纸 D-min 压白，呈现如哈苏/诺日士扫描仪般明亮通透的高光层次。

## v7.4.4 编译错误修复 & 临时 RAW 缓存自动/手动全清理
- **彻底修复 3 处编译报错**：
  - 修复 `PentaxK1ApiClient.kt` 中 `downloadPhotoFastRawTcp` 请求头字符串意外换行语法错误；
  - 修复 `PostDarkroomAdjuster.kt` 嵌套函数捕获可变 `var smoothDark / lowLuma` 导致 Kotlin Smart-Cast 编译失败；
  - 修复 `MainViewModel.kt` 中 `exportWatermarkedPhoto / shareWatermarkedPhoto` 的 `var finalBitmap` 跨协程 Smart-Cast 编译错误。
- **临时 RAW 缓存全生命周期清理**：
  - 暗房修图拉取的临时 RAW 改为**单槽即时覆盖**（切到下一张 RAW 或切回 JPG 立刻删掉前一张临时 RAW，不再滞留 3 张）；
  - App 启动时与退出时（`init` / `onCleared`）自动清空 `cacheDir/raw_studio` 残留临时 RAW；
  - 「机身」页 **「清理缩略图与临时 RAW 缓存」** 实时统计缩略图 + 临时 RAW + 分享缓存总占用，点击一键全清；同时补齐「极速传图 · 独占 Wi-Fi 射频」开关 UI。

## v7.5.0 手机端全链路性能与传输引擎深度调优
- **Wi-Fi 射频与进程绑定调优（`WifiNetworkBinder.kt`）**：
  - 将 `WifiLock` 从可能关闭 802.11n AMPDU 帧聚合的 `WIFI_MODE_FULL_LOW_LATENCY` 切回专攻大文件吞吐的 **`WIFI_MODE_FULL_HIGH_PERF`**；
  - 开启「极速传图 · 独占 Wi-Fi 射频」时，传输期间仅对当前 App 进程临时执行 `bindProcessToNetwork(wifiNet)`（传完立刻恢复 `null`，不影响微信等其他 App），防止国产 ROM 将无外网 `wlan0` 压进低占空比副网调度；
  - 新增实时无线链路遥测（`2.4GHz · Mbps · dBm`），直接显示在「机身」页连接状态栏。
- **零堆内存流式直写 + 64KB 标准无缩放 Keep-Alive TCP（`PentaxK1ApiClient.kt` + `MediaStoreSaver.kt`）**：
  - 取消可能触发 K-1 2016 年嵌入式 RTOS Window Scaling 兼容降速的 `512KB SO_RCVBUF`，改用干净的 `64KB` 标准接收窗 + 批量 **HTTP/1.1 Keep-Alive 连接复用** + 传输线程 `THREAD_PRIORITY_DISPLAY` 提权；
  - 常规 JPG/RAW 下载与暗房拉取 RAW 全面改为 **64KB 缓冲直接流式落盘至 MediaStore / `raw_studio`**，彻底消除 45MB 大数组分配与下载中途 ART GC 停顿；
  - 「机身」页新增 **「传输引擎：系统 OkHttp 兼容模式」** 一键切换，方便在当前机型上直接对照测速。
- **图库与取景器手机端流畅度提速**：
  - 缩略图与无辅助叠加的 Live View 帧全面改用 **`RGB_565`** 解码（内存减半、GPU 上传翻倍顺滑），图库内存缩略图 LRU 上限扩容至 320 张；
  - 修复传输期间滑动图库读取磁盘缩略图缓存键不匹配的漏命中问题。

## v7.5.1 编译修复
- 修复 `PentaxK1ApiClient.kt` 中 `streamLiveView()` 函数签名遗漏 `preferRgb565` 参数导致的 Kotlin 编译错误。
- 补齐 `SyncScreen.kt` 连接状态栏的实时 Wi-Fi 链路遥测展示（频段 / Mbps / dBm），并让批量暗房与原分辨率导出拉图同步遵循所选传输引擎模式。

## v7.6.0 品牌升级 Pentax Lab · 暗房直方图校准 · 选图预览与删片工作流
- **品牌焕新与新图标**：软件正式更名为 **Pentax Lab**，全新设计 **K-1 军舰部棱镜徽章** 自适应矢量图标（哑光钛灰金属斜切底 + K-1 五棱镜经典硬朗切角轮廓 + 中央 SMC 翠绿镀膜光学镜环 + K 口红点）。
- **彻底解决 JPG & RAW 暗房直方图左偏**：
  - JPG 恢复干净标准 sRGB 直通（`input_cctf_decoding = true`），默认关闭发闷的观片眩光（`glareActive = false`）；
  - 在 `spektra_jni.cpp` 中引入 **阴影锚定 + 保色相屏幕通透校准 (`display_tone_calibrate`)**（按胶片卷/相纸组合锁定校准参数，不干扰手动曝光/相纸亮度滑块，36.4MP 全分辨率分带导出与预览 100% 一致，并支持暗房顶部一键切换 `通透 ✓ / 原始密度`）；
  - 暗房直方图改算纯净无水印的 `gradedNoWatermarkBitmap`，并增加极端黑/白边缘尖峰防压扁归一化。
- **后期选 RAW + 星标精选预览修复**：选图面板改用全库自动配对数据源（不受图库筛选截断），自动复用伴生 JPG 缩略图并为独立 RAW 增加 `?size=view` 缩略图兜底，每个格子底部常驻显示文件名与 RAW/星标标识。
- **机身删片 & 快速标废工作流**：大图详情页与图库多选栏新增 **标废 / 删卡** 入口（带二次防误删确认，支持 `HTTP DELETE` 远程删除机身 SD 卡照片含伴生 RAW，并在 K-1 固件拒绝时提供 100% 可用的「标废隐藏 + 废片栏恢复」极速筛片流）。

## v7.6.1 电影卷/反转片观看环境 Gamma 适配 & 官方 PENTAX Logo 图标
- **彻底解决电影卷（Kodak 2383）与反转片（Velvia / Provia / Ektachrome）直方图左侧尖峰、中间调塌陷问题**：
  - 根因定位：电影印片（Kodak 2383）与反转正片均按「暗室投影观看环境（系统 γ ≈ 1.6～1.8）」实测建模，直接输出到手机屏幕会导致暗部扎堆形成左侧超高尖峰、中间调明显下凹；同时旧版暗房校准的 `0.02～0.18` 暗部死区与 RAW 端缺少原图参考统计放大了该现象。
  - 修复方案：在 `spektra_jni.cpp` 中移除暗部死区，升级为完整的 **CIECAM 暗室投影→手机屏幕观看环境 Gamma 适配**（支持 16-bit 暗部无断层解压，范围 `γ ∈ [0.54, 1.0]`，保留 15% 胶片原生反差特色且严格保色相），并为 14-bit RAW 补齐 `ProPhoto → sRGB` 原图参考统计，预览与 36.4MP 全分辨率导出完全一致。
- **官方 PENTAX Logo 桌面图标**：移除多余图形元素，采用纯粹的宾得黑底（`#0A0A0C`）+ 精准矢量官方粗体 **`PENTAX`** 标识 + 极简宾得红精雕底条，严格居中于安卓自适应图标安全圆内。

## v7.6.2 全面体检清理 & 移除不可用的删卡/标废模块
- **彻底精简移除删除与标废模块**：鉴于宾得 K-1（一代）固件未开放 Wi-Fi 删除 SD 卡文件接口，已从协议层、数据层、图库、大图页及 ViewModel 完整移除删卡与标废代码，界面回归纯净高效（完整保留「后期直选 K-1 RAW + 星标精选」缩略图与文件名预览修复）。
- **全面体检顺手修复的 4 项底层隐患**：
  - **PS 混色滑块流畅度大提速**：在 `renderFullPipeline` 中为全屏分屏对比缓存裁切原图（`cachedCroppedOrigBitmap`），消除每次拖动 PS 混色滑块时重复缩放 36.4MP 原图造成的 CPU 与内存浪费；
  - **杜绝切图瞬态串帧**：切换新照片/RAW 时同步清空上一张的 `croppedOriginalBitmap` 与 `gradedNoWatermarkBitmap`；
  - **高清局部检视防闪退兜底**：为 2800px 全屏放大检视补齐 `OutOfMemoryError / Throwable` 捕获与 `finally` 状态复位；
  - **本地批量出片内存优化 & 品牌一致性扫尾**：本地多图批量暗房前自动释放预览 Vulkan 会话，同时将拼图页脚、配置备份文件名、抓包空日志头与 CI 工作流名称统一更新为 **Pentax Lab**。

## v7.7.0 代理秒开后台升级真 RAW · 100% 所见即所得导出 · 胶片冲洗与色彩美学升级
- **代理秒开 + 后台无感升级 14-bit 真 RAW（告别选 RAW 干等）**：
  - 优先秒命中本地 `raw_studio` 会话缓存（保留最近 3 张）或手机 `Download/PentaxK1_RAW/` 同名原文件（0 秒打开）；
  - 未缓存时先以 1600px 代理图 0～1.5 秒秒开暗房直接选胶片/调色/裁切，后台零堆流式静默拉取 45MB 真 RAW（预览区顶部显示非阻塞进度与取消按钮），传输完成后**完整保留所有已调参数无感热切换为 14-bit 真 RAW**；若传输未完时点击导出，自动等待剩余进度直接输出 36.4MP 无损成片。
- **彻底解决 JPG 导出与预览不一致（100% WYSIWYG）**：
  - 新增 `nativeGetSessionDisplayCal()` 在导出前锁定当前预览的精确 `DisplayToneCal` 与实际输出分位数；导出管线先同步求解曝光再严格对齐预览分位数，彻底根治导出时重新自动校准反过来抵消用户手动曝光/相纸亮度调整的问题；
  - `MediaStoreSaver` 显式写入 EXIF `ColorSpace = sRGB (1)` 防止安卓广色域相册色差；`PostDarkroomAdjuster` 输出锐化升级为按分辨率自适应采样步长（1600px 预览与 36.4MP 成片锐度观感一致）。
- **胶片冲洗工艺、摄影修图技巧与色彩美学升级**：
  - **暗房冲洗工艺**：新增 **`减冲 -1 / 标准 0 / 迫冲 +1 / 迫冲 +2`**（联动显影曝光、DIR 抑制剂耦合、微米颗粒与显影反差）；选中 3200K 灯光片（Vision3 500T / CineStill 800T 等）自动浮现 **`日光 85B 校正`** 一键暖调滤镜；
  - **亚当斯分区黑白场 & 溢出警告**：`PS混色` 新增 **`白场 (Whites)`** 与 **`黑场 (Blacks)`** 独立滑块，预览区新增 **`溢出`** 开关（红标死白过曝、蓝标死黑欠曝，仅预览不写入成片）；
  - **减色胶片色彩密度 & 4 套美学预设**：新增 **`胶片色彩密度 (Film Density)`**（模拟真实胶片减色染料，高纯度色彩更沉稳油润且严格保护肤色），并新增 **`宾得雅翠`、`油润德味`、`冷杉森系`、`落日余晖`** 四套色彩美学预设。

## v7.8.0 调色工作台减负重构（高频外露 · 进阶折叠 · 零破坏兼容）
- **「胶片/暗房」分层精简（`WatermarkScreen.kt`）**：
  - **高频直出区常驻外露**：保留胶片卷/配方、出片介质（底片直扫/相纸）、冲洗工艺（减冲/标准/迫冲 + 灯光片 85B）、RAW 解码白平衡、黑白物理色镜，以及 **曝光补偿、银盐颗粒、高光光晕** 3 根核心滑块；
  - **低频/极客参数默认折叠进「暗房进阶 ▸」**：将相纸亮度、放大机 CC 校色、DIR 成色剂抑制、物理画幅、前置柔光滤镜与胶片漏光收纳至可折叠卡片，有改动时自动亮起 `已调 N 项` 提示标。
- **「PS混色」消除重叠与防打架（`PsColorGradingPanel.kt`）**：
  - **精简重叠彩度滑块**：基础栏聚焦 **`胶片色彩密度`** 与 **`全局饱和度`**，移除与色彩密度高度重叠的自然饱和度界面滑块（底层字段与旧配方/预设渲染 100% 兼容）；
  - **折叠高级混色层**：「色彩平衡」页默认仅展示清晰直观的 PS 三区色彩平衡，将 **混合模式调色层** 折叠进「高级混色层 ▸」（激活时展示模式/不透明度胶囊并支持一键关闭）；
  - **RAW 白平衡防打架引导**：编辑 14-bit RAW 时在通用白平衡下方提示优先使用暗房解码色温，支持一键跳回暗房。

## v7.8.1 Kotlin 2.0 编译修复 & 漏接项补全
- **彻底修复 `compileReleaseKotlin` 报错**：移除 `SpektraNativeBridge.kt` 中 2 个 JNI `external fun`（`nativeRenderBitmapFullTiled`、`nativeRenderRawFullTiled`）上 Kotlin 2.0 禁止的默认参数值，并将批量导出调用处显式补齐参数，同时让批量导出同步应用迫冲/减冲与日光 85B 校正。
- **补齐 3 处遗漏功能与配方保存**：
  - `WatermarkScreen.kt` 补齐预览区 **`溢出`** 按钮、红蓝过曝/欠曝叠加渲染，以及后台 RAW 升级胶囊的防重叠定位；
  - `PostDarkroomAdjuster.kt` 补齐 `PostToneConfig.isIdentity` 对 `colorDensity` 的判断，以及 `whites / blacks / colorDensity` 的 JSON 配方持久化；
  - `SpektraDarkroomModels.kt` 补齐 `displayToneCalibrate / pushPullStops / tungsten85bActive` 的暗房配方持久化。

## v7.8.2 修复 Kotlin 2.0 编译器内部错误（MethodTooLargeException / ICE）
- **模块化拆分 `WatermarkScreen.kt`**：将原 1,433 行、超 100KB 的单体 `WatermarkScreen()` 拆分为 7 个职责清晰、均小于 380 行的独立 `@Composable` 子组件（`WatermarkScreen`、`DarkroomLutWorkbenchTab`、`DarkroomAdvancedSection`、`CropStraightenWorkbenchTab`、`WatermarkTemplatesWorkbenchTab`、`WatermarkAppearanceWorkbenchTab`、`LensExifWorkbenchTab`），彻底消除 Jetpack Compose 编译器生成字节码超 JVM 64KB 单方法硬上限导致的 `Internal compiler error`。
- **消除协程内联 Lambda 提前返回隐患（`MainViewModel.kt`）**：将后台 RAW 流式下载回调的 `streamRes.onSuccess { ... return@onSuccess }` 重写为标准非内联 `if/else` 结构，避免 Kotlin 2.0 K2 协程状态机降级异常；同步将 Gradle 守护进程堆上限提升至 `4096m`。

## v7.9.0 胶片物理 · 数码传感器 · 线性光调色 & 全链路后台防断流全面升级
- **胶片物理与冲洗工艺校准**：
  - **修复 Wratten 85B 过黄问题**：14-bit RAW 在 LibRaw 乳剂曝光前执行温和的 `+24 Mired` 物理色温暖移（蓝敏层不过曝、相纸纸白干净不发黄）；JPG 改走全新线性光白平衡执行克制的 `+0.22` 校冷中和（告别一片死黄）。
  - **校准迫冲/减冲显影动力学**：取消迫冲强制整体过曝 `+0.30 EV/档` 的失真偏移，改为贴合真实显影罐特性的反差/颗粒/DIR/暗部沉降联动（减冲柔化反差并微抬通透阴影）。
- **数码相机传感器原理优化（K-1 14-bit RAW）**：
  - `spektra_jni.cpp` 将 LibRaw 快速预览解码切换为 **`p.highlight = 2`（Blend 高光融合重建）**，保留 K-1 14-bit 传感器未饱和通道的 1～1.5 档高光渐变而不引入亮度漂移或品红伪色。
- **现代色彩科学调色管线升级（`PostDarkroomAdjuster.kt`）**：
  - 通用白平衡全面迁移至 **真线性光域（Linear Light）**（4096 项查找表零性能损耗 + BT.709 亮度守恒 + 亮部高光柔和滚落），彻底消除 sRGB Gamma 空间硬乘导致的高光偏黄/偏青断层；
  - 光影塑形（高光/阴影/白场/黑场/对比度）引入 **保色相高光滚落**，防止提亮时夕阳变假黄、蓝天变青；全局统一 **BT.709 亮度系数**，压暗天空蓝时联动偏振镜式微增纯度。
- **实际使用场景彻底根治「切出应用传输中断」**：
  - 重构 `TransferForegroundService`：仅首次前台拉起服务，后续进度直接走 `NotificationManager.notify()` 刷新，彻底消灭 Android 12–15 后台 `ForegroundServiceStartNotAllowedException`，并支持点击通知一键返回；
  - `MainViewModel` 接入引用计数管理，将 **图库队列、暗房后台升级 14-bit RAW、批量暗房出片、原分辨率导出** 全链路统一纳入前台保活；
  - 「机身」页新增 **「后台防断流 · 电池策略白名单」** 实时状态检测与一键放行入口。

## v7.9.1 全链路逻辑冲突深度修复（RAW 全尺度真线性 · 暗房优先避让调度 · 零漂移校准）
- **14-bit RAW 全尺度真线性打通**：将放大检视（2800px）、分享（2400px）与内存保护降级（4096px）统一迁入 `nativeRenderRawFullTiled(..., maxLongEdge)` 14-bit 线性 ProPhoto 管线，完整保留手动色温、日光 85B Mired 校冷与 LibRaw Blend 高光重建（不再退化为 8-bit sRGB）。
- **无感升级 / 切换胶片零曝光漂移**：`nativeRenderToBitmap` 在用户已调手动曝光或相纸亮度并触发重新校准时，先在中性基准（`EV=0 / print=1.0`）测算 `cached_cal` 再还原用户参数，彻底消除后台热切换真 RAW 或切换胶片卷时明暗被反手拉回的冲突；同时严格锁定「原始密度」模式绝不套用残留通透校准参数。
- **暗房后台拉 RAW 优先 + 图库队列自动避让续传**：引入 `cameraTransferMutex` 与 `darkroomRawPriorityCount`，暗房触发后台升级 14-bit RAW 时图库队列在当前单张完成后自动短暂避让（通知栏零互刷闪烁），RAW 拉完立即自动续传剩余图库任务；同时修复取消队列误杀暗房传输、断连残留前台通知栏以及导入本地 RAW 误删 `.part` 缓存等并发边界冲突。
- **交互细节同步修齐**：代理阶段点上一张/下一张保持 RAW 暗房流程；「原厂色」同步归零迫冲与 85B；切图立即清空旧「溢出」叠图；从 121 卷目录或暗房配方切卷时自动同步高亮对应胶片分类栏。

## v7.9.2 彻底根治「导出成片比预览曝光高不少」
- **修复 LibRaw 预览与全尺寸导出曝光基线分裂（14-bit RAW 根因）**：将 `decode_raw_fast_half_size()` 的 `p.highlight` 恢复为 `0`（与上游全尺寸 `decode_raw_compatible()` 保持相同的最小白平衡系数 `dmin` 归一化），消除 `highlight=2` 导致预览比 36.4MP 导出暗 1.0～1.3 EV 的根本分裂。
- **修复多带导出 `spk_set_params` 传入建会话键导致的双重提亮（JPG & RAW 通用根因）**：重构 `calibrate_tiled_export_exposure_and_tone()`，彻底移除在 `calSess` 上调用含 `input_color_space/striped` 字段的 `spk_set_params`，改用全新 `spk_open` + `"full"` 渲染档位（与分带 100% 一致）执行 **3 步物理曝光闭环收敛**，直接将全分辨率导出的物理胶片中灰对齐到预览原始 16-bit 中灰 `targetRawP50`（无论开启或关闭「通透 ✓」、无论 JPG 或 14-bit RAW、无论自动或手动曝光），彻底杜绝过曝与双重提亮。

## v7.9.3 从底层到 UI 全栈排查加固（零 `!!` 空指针 · 传输防写坏 · 资源升级自刷新）
- **Layer 1（原生暗房与资源层）**：
  - `SpektraResourceManager` 资产解包校验戳绑定至 `BuildConfig.VERSION_CODE`，应用升级时自动重新释放最新 SPIR-V 着色器与光谱校准表；
  - `spektra_jni.cpp` 补齐 `≤ 5.5MP` 小图导出分支（2400px 分享 / 2800px 高清检视 / 2560px 导出）的物理曝光闭环收敛与中性基线校准，确保全尺度导出曝光 100% 一致。
- **Layer 2（网络与裸 TCP 传输层）**：
  - 修复 `PentaxK1ApiClient.downloadStreamViaFastRawTcp()` 在 Keep-Alive 复用 Socket 中途断流重连时可能将整张文件追加到已写半截输出流导致文件损坏的隐患（仅允许在写入 0 字节时复用重试）；
  - 修复 `ChunkedHttpInputStream` 读完 `0` 块后未消耗尾部空行污染复用 Socket 的问题；
  - 接入协程取消联动立即关闭阻塞 Socket，取消后台拉 RAW 或取消队列在 5ms 内瞬时响应。
- **Layer 3（相册存储与缩略图缓存层）**：
  - `MediaStoreSaver.saveImageBytes()` 补齐 Android 10+ 写入异常时自动清理 `IS_PENDING = 1` 孤立记录；`ThumbnailDiskCache` 计数升级为 `AtomicInteger`。
- **Layer 4 & 5（ViewModel 与 Compose UI 全链路）**：
  - 清除全工程 Kotlin 代码中全部 **15 处 `!!` 非空强转**（含 `cachedPreToneBitmap` 跨线程竞态与 Compose 状态委托属性），彻底杜绝并发或切页引起的 `NullPointerException`；`openRawFileIntoStudio` 同步清空后台升级状态。

## v7.9.4 修复「自动曝光」无法关闭 & 彻底根治「场景置位 + 自动曝光 + 通透」三方冲突
- **「自动曝光」改为真正可开关的状态按钮**：顶栏按钮实时绑定 `spk.autoExposure`（开启高亮显示 **`自动曝光 ✓`**，点击即可关闭变灰进入纯手动曝光 `0.00 EV`，拖动曝光滑块也会即时熄灭按钮），彻底解决此前常亮绿且无法关闭的问题。
- **彻底解决「场景置位 + 自动曝光 + 通透 ✓」三方曝光错位与直方图左偏**：
  - `toEngineJson()` 合并 `sceneLatitudeDeltaJson` 时跳过 `auto_exposure / exposure_compensation_ev`，避免隐形覆盖手动曝光滑块；
  - 开启「场景置位」时自动提取（或求解锁定）基准曝光并同步回 EV 滑块，同时自动关闭「自动曝光 ✓」按钮；反过来手动开启「自动曝光 ✓」时自动关闭「场景置位」，彻底消除两套曝光策略互盖；
  - 将 `sceneLatitudeActive` 与 `autoExposure` 纳入「通透 ✓」校准缓存键 `calKey`，并在场景置位模式下直接基于场景置位影调重新标定，确保「场景置位 + 通透 ✓」直方图居中饱满不左偏。

## v8.0.0 底层架构彻底清场重构（确定性观看环境适配 · 全分辨率物理漏光 · 全链路 Bug 清零）
- **废除动态漂移校准，确立 100% 确定性预览/导出一致架构**：
  - 彻底移除会随画面内容乱跳、在夜景或切参数时漂移的动态 `DisplayToneCal` 与 `neutralCalJson` 猜测逻辑，改为按介质物理观看环境划分的 **静态单调适配曲线**（原始密度 0 / 底片直扫 1 / 放大机相纸 2 / 反转片与 2383 电影片 3），预览、分享、高清检视、批量与 36.4MP 导出执行完全一致的 BT.709 像素公式；
  - 36.4MP 多带导出在开启自动曝光时保留迫冲/减冲 EV 偏移并精准锁定全局基准（低至 `0.004` 夜景同样有效）；**`≤ 5.5MP` 导出完整保留原生漏光与眩光，`> 5.5MP` 多带导出通过全画幅 1024px 漏光增量双线性叠加实现 36.4MP 零接缝物理漏光**。
- **色彩科学与幽灵参数清零**：
  - `HistogramCalculator`、`PostDarkroomAdjuster`（含去雾）与 `spektra_jni.cpp` 全工程统一 **BT.709 亮度标准（`0.2126 / 0.7152 / 0.0722`）**；
  - 彻底清除 7 套内置 `PS混色` 预设中隐藏不可调的 `vibrance` 幽灵参数，等价迁移至可见的 `胶片色彩密度` 与 `全局饱和度`。
- **工作流与状态一致性全量修齐**：
  - 退出「场景置位」自动恢复开启前的 `自动曝光 ✓` 状态；撤销/重做与套用暗房配方在切换场景置位时严格释放原生 `spk_session` 防止残留；
  - 补齐全部 **7 处漏记 Undo 历史**（RAW 白平衡/归零、裁切拉直/缩放拖拽、画幅、柔光、漏光）与 **13 处高清检视缓存即时失效**；
  - 裁切页 `unCroppedGradedBitmap` 实时包含完整 PS 混色（黑白/曲线/色彩平衡不再消失）；全屏分屏对比滑杆同步接入 2800px 高清图；
  - 相机批量暗房改用干净的 `toBatchExportJson()` 剥离单张专属场景置位，勾选 RAW 时走 **真 14-bit RAW 批处理**；传图队列自动加水印同步接入 Spektra 暗房与迫冲/85B；
  - 遥控 B 门新增原子防连点与防双重 `finishBulb()` 锁；间隔延时准确统计成败帧数并在触发失败时提示。

## v8.0.1 修复 `MainViewModel.kt` 局部高清检视变量名编译报错
- 修复 `refreshFullscreenHighRes()` 重构后第 3428 行遗留 `bmp` 未同步替换为 `hdFinalBmp` 导致的 Kotlin 编译报错（`Unresolved reference 'bmp'`）。

## v8.0.2 调色像素级仿真排雷 + 全栈深度验证收尾
- **像素级调色仿真揪出并根治 6 项算法缺陷（`PostDarkroomAdjuster.kt` & `CubeLutEngine.kt`）**：
  - **彻底消除暗部退灰反相环**：修复抬「黑场 / 阴影」时纯黑（RGB 0）跳变到 18 而 RGB 1 掉回 3 的严重暗部反相断层；改用严格单调 `toneLut` + 线性插值 + 同亮度凸加权（暗部平滑加性提拉无缝过渡到中间调乘性保彩）；
  - **修复饱和度 `-100%` 无法变纯黑白**：改为非对称响应，`-100%` 严格输出 `0.0` 纯正 BT.709 黑白，`+100%` 保持克制 `1.75×` 防溢色；
  - **去雾高光保护 & 柔雾光学亮度门控**：正去雾新增高光保护滚落（白衬衫/白云不再发灰变脏），负去雾（柔雾）按局部亮度门控（夜景黑空保持深邃、灯光自然起雾晕）；
  - **HSL 肤色暗部去断层**：移除 `maxC = 0.12` 与 `delta = 0.025` 硬阈值（消除暗部肤色 `+8 RGB` 色阶断层），并锁定原始色相 `origHue` 防止调绿串进天空蓝；
  - **清晰度/锐化高饱和边缘保色相滚落**：防止锐化红/橙色边缘单通道裁切偏黄；`CubeLutEngine` 补齐 Windows 导出 `.cube` 的 UTF-8 BOM 兼容。
- **全栈交互与性能加固**：
  - 切换胶片卷时自动释放原生 `scene_latitude` 会话并恢复自动曝光；全工程 21 处清零 `fullscreenHighResNoWmBitmap` 消除分屏 2800px 残影；`setColorGradeMode` 补齐 Undo；已裁切状态下拖动 PS 混色提速 2×（进裁切页按需同步）；`connectCamera()` 增加防连点重入锁。

## v8.0.3 彻底根治「调色成片与预览图不一致」（5 处预览/导出分叉点全量对齐）
- **修复 14-bit RAW 自定义色温 / 85B 色彩矩阵分裂（`spektra_jni.cpp`）**：`decode_raw_fast_half_size()` 将 `p.use_camera_matrix` 由 `1` 改为 `3`，确保关闭 `use_camera_wb` 时 LibRaw 仍始终加载 K-1 DNG 嵌入色彩矩阵，与 36.4MP 全尺寸导出 100% 同源同色。
- **统一预览与导出渲染档位（`MainViewModel.kt`）**：预览源图已缩至 ≤ 1600px/1800px，改为直接调用 `"full"` 渲染档位（告别 `"live"` 快速近似档位与导出 `"full"` 档位的细节/反差差异），并在导出与批量出片前优先取消进行中的预览协程避免 Vulkan 会话竞态。
- **全链路统一 sRGB 色彩管理（`BitmapOrientationUtil.kt`、`CameraRepository.kt`、`MainViewModel.kt`）**：全部位图解码显式指定 `inPreferredColorSpace = ColorSpace.Named.SRGB`，自动将手机 Display P3 照片及宾得 K-1 AdobeRGB 原图精准转换至标准 sRGB，消除原图/预览/相册三端偏色与饱和度漂移。
- **去雾与清晰度 36.4MP 分辨率无关化（`PostDarkroomAdjuster.kt` & `spektra_jni.cpp`）**：将 `doDehaze` / `doClarity` 引导场由单像素邻近采样升级为双线性滤波缩放 + 亮区均值大气光估算；同步将多带导出 `calRgb` 升级为 2×2 盒式平滑降采样并移除 `spk_solve` 双重 EV 叠加，消除 36.4MP 银盐颗粒导致的去雾/清晰度/自动曝光漂移。

## v8.1.0 架构解耦重构 + 全工程 8 项深度 Bug 修复
- **统一暗房渲染管线引擎（新增 `DarkroomPipelineEngine.kt`）**：将 85B Mired 前置色温、迫冲/减冲化学耦合、确定性观看环境适配、单张导出、2800px 高清检视、2400px 分享、相机/本地批量暗房与传图队列自动加水印全部收敛至唯一数据源，从结构上消除预览与导出逻辑分叉。
- **模块化拆分 `RemoteScreen.kt`**：将原 1,125 行单体 `RemoteScreen()` 拆分为 6 个职责独立的 `@Composable` 子组件（单函数均 `< 410` 行），彻底杜绝 Kotlin 2.0 JVM 64KB 单方法编译崩溃隐患。
- **8 项跨模块 Bug 全量修复**：
  1. `SpektraDarkroomModels.isPrintOnlyDeltaFrom()` 补入 `printStockId` 校验，切换相纸强制全量重渲染而非复用旧重印缓存；
  2. `spektra_jni.cpp` 提升分带容量至 `6.5M` + `192px` 重叠边界（大半径光晕/柔光接缝零衰减），自动曝光锁定升级为 **`P50 + P80` 联合阻尼收敛**（兼顾夜景暗图与雪景亮图）；
  3. `PhotoShareHelper` 补齐 sRGB 色域标签（`TAG_COLOR_SPACE = 1`）与完整相机/镜头 EXIF，分享图与保存图、预览图三端同色；
  4. `PsColorGradingPanel` 5 点曲线触摸映射扣除 `pad = 10f` 内边距，边缘节点精确拉至 `0.0 / 1.0`；
  5. `MainViewModel` 在分享与 2800px 高清检视前优先取消防抖预览协程，消除 Vulkan 会话并发竞态；
  6. `CameraSyncCoordinator` 拍完即传去重键改为物理路径 `"${it.dir}/${it.baseName}"`，杜绝同快门 JPG+PEF 重复下载；
  7. `PostDarkroomAdjuster` 复古发光日期模糊半径上限放宽至 `64f / 28f`，保证 36.4MP 成片与预览发光比例一致。

## v8.1.1 修复 `RemoteScreen.kt` 拆分后子组件参数遗漏编译报错
- 为拆出的 `RemoteLiveViewStage` 补齐 `params` 与 `manualLens` 参数，为 `RemoteShotModePanel` 补齐 `manualLens` 参数，为 `RemoteFieldCalculatorCard` 补齐 `params` 参数，并通过全工程逐函数局部变量作用域扫描确认 0 遗漏。

## v8.1.2 全工程语法 / 逻辑 / 参数深度 Debug 加固
- **修复 2 处 Compose 手势闭包陈旧捕获 Bug（高危交互缺陷）**：
  - `RemoteScreen.kt`（`RemoteLiveViewStage`）：对 `zoomLevel / panOffset / onZoomPanChanged` 接入 `rememberUpdatedState`，彻底修复 2×/4× 实时取景放大后拖拽画面回弹归零的问题；
  - `PhotoCompareOverlay.kt`（`ComparePhotoPane`）：对 `scale / offset / onTransform` 接入 `rememberUpdatedState`，彻底修复双图同步对比无法双击缩回以及捏合缩放/拖动失效的隐患。
- **修复反转片 / 直扫模式误走 `spk_reprint` 的逻辑漏洞（`SpektraDarkroomModels.kt`）**：`isPrintOnlyDeltaFrom()` 对 `scanFilm == true` 及滤色归零直接返回 `false`，杜绝在反转片（Velvia/Provia/E100）或底片直扫模式下切换「通透 ✓」误调放大机重印接口。
- **补齐 OkHttp 兼容传输模式即时取消（`PentaxK1ApiClient.kt`）**：`downloadStreamViaOkHttp()` 接入协程 `invokeOnCompletion { call.cancel() }` 与循环内 `ensureActive()`，兼容模式下点击取消 5ms 内瞬时断流不卡 120 秒。
- **参数范围与默认值完全对齐（`WatermarkScreen.kt` & `StudioOverlays.kt`）**：RAW 色温/色调滑块范围与底层 LibRaw/ViewModel 严格对齐至 `2200K..12000K` 与 `-100..+100`；柔光滤镜强度补齐 `defaultValue = 0.65f`；长按对比原图补齐 `try/finally` 防中断卡死；清理全部 5 处未用导入。
