# QuickOcr

一款完全离线的 Android 屏幕文字提取工具：随时框选屏幕上的一块区域，把里面的文字识别出来并复制到剪贴板，全程不离开当前应用。

适合阅读扫描版 PDF、图片笔记、截图、网页长图时，快速取出其中一小段文字。

## 功能

- **框选 / 全屏识别**：任意界面呼出入口 → 屏幕冻结 → L 型标尺拖框选区或点「全屏识别」→ 识别；结果页支持直接**重选区域**微调，无需重新截屏
- **三种结果操作模式**：
  - **逐字选择（默认）**：支持直接划选、点起点再点终点、拖动蓝色水滴手柄以及 `起点 ◀ / ▶`、`◀ / ▶ 终点` 单字微调
  - **按行勾选**：逐行勾选、长按单行直接复制、一键全选 / 复制全部
  - **快捷编辑**：直接在结果面板内修正个别错别字后再复制
- **完全离线**：PP-OCRv6 Tiny 端侧模型，支持 720p 标准 / 1080p 高精度档位切换，自适应留白扩边与视觉行聚类排序，不联网、不上传任何画面
- **三种入口，可同时使用**
  - 悬浮球：自动贴边吸附与位置记忆，闲置 2.5 秒半透明缩小停靠，点一下即截
  - 通知栏：按需开启；关闭应用入口通知后，无障碍截图不需要应用前台服务通知，Android 仍可能显示系统隐私提醒
  - 下拉磁贴：在应用内点「下拉控制中心磁贴」，经系统确认后加入控制中心
- **每行换行开关 & 内存最近识别**：自由控制多行拼接是否插入换行；纯内存暂存最近 5 条记录（退出即清空），误关面板也可找回
- **不切界面**：关闭悬浮层即回到原应用

## 安装

从 [Releases](https://github.com/MiaoMiaoChongChong/QuickOcr/releases) 下载已签名的 APK 安装。覆盖升级需要使用与已安装版本相同的签名证书。

- 需要 **Android 11（API 30）及以上**
- 首次使用请在应用内完成授权（见下）

## 权限说明

| 权限 | 用途 |
| --- | --- |
| 无障碍服务（推荐） | 只在主动触发时调用系统截屏接口。使用无障碍截屏并关闭应用通知入口后，不需要应用自己的录屏前台服务通知；Android 可能在服务开启一段时间后显示系统隐私提醒 |
| 悬浮窗 | 显示悬浮球、框选层与逐字选字面板 |
| 录屏（备用） | 未开启无障碍时作为备用截屏方式（Android 14+ 系统要求投影期间保留一条通知） |
| 通知 | 仅在开启「通知栏入口」或使用录屏备用通道时使用 |

无障碍服务**不读取界面文字、不监听输入、不联网**，只用于在主动触发时截取屏幕图像。

小米 / HyperOS 设备若提示「受限制的设置」，请先到「应用信息 → 高级设置 → 允许受限制的设置」，再开启无障碍服务。

## 使用

1. 打开应用，开启**悬浮窗权限**。点**无障碍截屏**确认用途并开启服务，或点**录屏备用通道**授权。升级后已启用无障碍的用户也需在应用内确认一次用途。
2. 在「识别入口」按需开启悬浮球、通知栏入口或下拉磁贴
3. 在任意界面呼出入口 → 拖框或点「全屏识别」→ 逐字划选 / 按行勾选 / 编辑 → 复制即回原应用

录屏授权期间，每次触发才接收画面，取到截图后暂停输出。再次点「录屏备用通道」可结束授权。通知栏「退出」会关闭悬浮球、结束截屏并清空最近识别。

## 从源码构建

- JDK 17、Android SDK（compileSdk / targetSdk 36）、Android Gradle Plugin 8.10.1。仓库内的 Gradle Wrapper 固定使用 Gradle 8.11.1。
- Windows PowerShell 执行 `.\gradlew.bat assembleRelease`，macOS / Linux 执行 `sh ./gradlew assembleRelease`。产物位于 `app/build/outputs/apk/release/`。
- 检测模型位于 `app/src/main/assets/models/det/inference.onnx`，识别模型与配套词表位于 `app/src/main/assets/models/rec/`。三个文件随 APK 打包。点击识别时在隔离进程中加载模型，15 秒内重选可复用，关闭面板或识别结束后闲置 15 秒即解除绑定，交由系统回收识别进程。
- Release APK 需要通过 `QUICKOCR_RELEASE_STORE_FILE`、`QUICKOCR_RELEASE_STORE_PASSWORD`、`QUICKOCR_RELEASE_KEY_ALIAS` 和 `QUICKOCR_RELEASE_KEY_PASSWORD` 配置你自己的签名密钥。未配置时 Gradle 会生成未签名 APK，适合后续签名，不会使用 Android debug 密钥。

## 隐私

应用不声明网络权限，不含统计、广告或上传逻辑；识别模型与所有数据都留在设备上。

## 开源依赖

- [PaddleOCR / PP-OCRv6 Tiny](https://www.paddleocr.ai/main/version3.x/inference_deployment/cross_platform/android_deployment.html) 文字检测、识别模型与词表
- [PaddleOCR Android SDK](https://github.com/PaddlePaddle/PaddleOCR/tree/5cf92330404ea5860077b488557bdce2268e980e/deploy/ppocr-android/ppocr-sdk) 的主源码位于 `ppocr-sdk/`，适配了动态检测尺寸、逐批取消和内存管理
- [ONNX Runtime](https://github.com/microsoft/onnxruntime) 端侧推理、[OpenCV](https://github.com/opencv/opencv) 图像处理
- AndroidX、Kotlin 协程

各依赖遵循其原有许可证。

## 许可证

[MIT](LICENSE)
