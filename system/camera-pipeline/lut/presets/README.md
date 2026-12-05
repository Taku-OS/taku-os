# 原创胶片预设 v1

此目录保留 effect 生产依赖所需的 10 个 Taku 原创多层预设、程序纹理及缩略图元数据。实际缩略图和研究图未导入；`thumbnail-pins.json` 固定既有文件名与 SHA，保持生成的生产 catalog 字节一致。颜色由现有 SDR Recipe 编译为 33³ LUT；灰尘、划痕、漏光、光斑和纸张纹理由 `generate.py` 程序生成。没有读取、提取或打包 Dazz APK 的 LUT、纹理、字体、shader、库或代码。

所有新增代码、预设、纹理、日期数字和缩略图采用仓库现有 `LicenseRef-Taku-OS-Internal` 条款，不据此授予新的公开发行许可。`assets/manifest.json` 逐项记录来源、许可、格式、颜色空间、alpha、尺寸、字节上限、生成器版本和 SHA-256。纹理 SHA 对应 128×128、big-endian ARGB 原始字节，不是 PNG 或压缩数据的 hash。

```sh
# 重建源码目录的受控资源；只有显式运行此命令才写入生成文件。
python3 system/camera-pipeline/lut/presets/generate.py
# 构建前只校验，任何不一致或符号链接均拒绝。
python3 system/camera-pipeline/lut/presets/generate.py --check
```

`FilmAssets.java` 与 `FilmCatalog.java` 是生成文件，修改应从生成器开始。目录和 SHA 受版本控制；运行时不从请求里的文件路径读资源。内置压缩纹理解码有长度限制，并在预设准备阶段重新核验像素 hash。所有层在发布前展开到受限数组，逐帧不解码、不读磁盘。

| ID | 名称 | 主要特征 |
| --- | --- | --- |
| warm-film | 暖调胶片 | 暖色、冷影暖高光、颗粒、灰尘、暗角 |
| cool-film | 冷影胶片 | 冷色、划痕、颗粒、轻微色差 |
| faded-vintage | 褪色旧片 | 低饱和、纸纹、柔焦、颗粒 |
| mono-grain | 银盐黑白 | 黑白对比、颗粒、灰尘、胶片边框 |
| lomo-contrast | 浓郁 Lomo | 高饱和、高对比、暗角、漏光 |
| disposable | 一次性相机 | 暖色、漏光、灰尘、日期 |
| instant-color | 即时彩色 | 柔和暖色、纸纹、拍立得式边框 |
| night-flash | 夜闪光斑 | 冷色、光斑、暗角、日期 |
| dusty-film | 尘封胶卷 | 低饱和、划痕、灰尘、撕纸边框 |
| date-film | 日付胶片 | 暖色、颗粒、灰尘、白边、日期 |

当前相框是原画布内的覆盖层，未实现新增画幅或图像裁切。日期仅支持原创 3×5 数字、琥珀色、右下角 `yy.mm.dd` 和显式 UTC offset；画布太小时隐藏完整日期。没有显影动画、独立日期/边框 UI、系统 Camera2 滤镜选择 UI。旧胶片设备记录不包含本次 Pixel 验收。本次仅完成本地源、SDK/NDK 和 host 验证，平台构建、策略和 Zoom 对端仍未验，见 [Pixel 接入说明](../../README.md#build-the-optional-development-image)。
