<div align="center">

<img src="assets/readme/icon.png" width="120" alt="Tsuzuri 图标">

# Tsuzuri-缀合

HyperOS 4 交互增强模块：小窗、应用索引、识屏、复制直达。

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![Platform](https://img.shields.io/badge/HyperOS-4-orange.svg)
![Android](https://img.shields.io/badge/Android-17-3DDC84.svg)
![LSPosed](https://img.shields.io/badge/LSPosed-API%20102-8A2BE2.svg)

</div>

Tsuzuri 是一个 LSPosed 模块，把各家系统里成熟的交互设计带到 HyperOS 4，并使用超级岛、控制中心、传送门等系统入口接入。

所有功能默认关闭，可单独开关。不修改系统分区，关闭功能后不安装对应 hook。

## 亮点

| 功能 | 你能得到什么 |
| --- | --- |
| **扇形小窗** | 底角上滑展开应用环，松手用小窗打开，支持应用、快捷方式、导出页面与从应用创建的快捷项 |
| **侧滑索引** | 边缘滑动按拼音找应用，提供高斯模糊和液态玻璃背景 |
| **识屏增强** | 更多应用可识字，卡片可编辑、分享、播放动图和实况，支持纯本地二维码直达、窗内原位翻译与 PP-OCRv6 多语种端侧 OCR |
| **复制直达** | 内置 118 个平台规则，复制链接或口令后在超级岛预览并跳转 |
| **小窗多开与增强** | 所有应用可多开；支持 Flyme 风格小窗跳转（设置 / 搜索 / 游戏 / 小窗跨应用 / 分享 / 通用跨应用）、全部通知下拉小窗、超级岛下拉摆放同步与丝滑动画优化；轻量小窗任意方式新开均不进最近任务卡片（全屏后转正），迷你小窗长按静音/缩放/互换、双击主副互换 |

## 功能

<sub>示例中的应用图标来自酷安 [@NURKE_](https://www.coolapk.com/u/2131758) 的图标包「补全计划One」，不随 Tsuzuri 提供。</sub>

### 手势与小窗

<table>
  <tr>
    <td width="280" align="center">
      <img src="assets/readme/fan-window.gif" width="240" alt="从底角呼出扇形并用小窗打开应用"><br>
      <sub>底角上滑，松手进入小窗</sub>
    </td>
    <td>
      <b>扇形小窗</b>
      <ul>
        <li>支持应用和快捷方式，可手动排序</li>
        <li>触发区域、布局和动画均可调整</li>
      </ul>
    </td>
  </tr>
  <tr>
    <td width="280" align="center">
      <img src="assets/readme/side-index.gif" width="240" alt="沿屏幕边缘滑动按字母查找应用"><br>
      <sub>沿字母条滑动，松手打开应用</sub>
    </td>
    <td>
      <b>侧滑索引</b>
      <ul>
        <li>中文应用按拼音分组，可显示收藏和最近使用</li>
        <li>背景支持高斯模糊和液态玻璃</li>
      </ul>
    </td>
  </tr>
</table>

### 识屏

<table>
  <tr>
    <td align="center" width="33%">
      <img src="assets/readme/recognition-image.gif" width="240" alt="识别图片和页面文字"><br>
      <sub>长按识别图片，同屏选取文字</sub>
    </td>
    <td align="center" width="33%">
      <img src="assets/readme/recognition-document.gif" width="240" alt="识别文档页面"><br>
      <sub>文档页面识别</sub>
    </td>
    <td align="center" width="33%">
      <img src="assets/readme/recognition-live.gif" width="240" alt="在卡片内播放实况照片"><br>
      <sub>长按后在卡片内预览实况</sub>
    </td>
  </tr>
</table>

- 更多应用可识字，支持整页翻译、复制和分享。
- 卡片可编辑、分享，并播放动图和实况。
- 控制中心磁贴一键识别整屏。

### 复制直达

<img src="assets/readme/copy-direct.png" width="760" alt="复制直达在十个平台上的展开卡片">

<sub>同一套卡片适配各平台的封面、标题、作者和品牌色</sub>

- 内置 118 个平台规则（含主流与小众网盘、磁力/电驴/迅雷链），可在超级岛或原生胶囊中提示。
- 自动清理链接跟踪参数，支持快递单号和自定义规则。

### 出行上岛

<img src="assets/readme/transit-island.png" width="760" alt="出行上岛在内地的六个主要城市与全球十六个知名地铁站上的展开卡片">

<sub>国内复用小爱围栏一键亮码，海外离线覆盖 72 城 7,094 站，适配各城几何地铁徽章与官方线路色</sub>

- 接管高德、百度、腾讯、Google Maps 等常驻导航通知映射到超级岛，胶囊支持 14sp 无缝循环滚动。
- 国内进地铁自动弹多色线路大岛并内嵌乘车码图标直达亮码；海外通过 `system_server` 被动定位与动态地理围栏零额外耗电纯提醒，支持模块内多镜像手动更新站点数据。

### 其他

| 功能 | 说明 |
| --- | --- |
| 建议与胶囊 | 聚合管理新应用 / 音乐 / 临时常亮建议、传送门胶囊显隐，支持小爱与传送门胶囊点击周围区域退让为贴边图标（点击重展）与统一超时退出 |
| 分享面板排序 | 常用应用固定在分享面板最前（支持贴背屏、小米互传等无桌面图标分享目标） |
| 精简选字菜单 | 选中文字时不显示问小爱和 AI 写作 |
| 完美状态栏 | 截图、录屏时满格显示，并隐藏通知图标和超级岛 |
| 状态栏样式 | 自定义环形 / 竖条 / 纯数字电池；超级岛挡住的通知图标直接消失、隐藏省略点 |
| 完美小部件 | 桌面第三方小部件风格统一（网格/圆角/无字/比例/流光）、任意堆叠与拖入负一屏；负一屏解除尺寸限制并支持添加本机小部件 |

## 兼容性

| 项目 | 要求 |
| --- | --- |
| 系统 | HyperOS 4（Android 17） |
| 已测试设备 | Xiaomi 17 Pro |
| 框架 | LSPosed，支持 libxposed API 102 |
| 权限 | Root |

## 安装

从 [Releases](https://github.com/KotoriInSky/Tsuzuri/releases) 下载安装，日常使用选 release 包，调试选 debug 包。

## 反馈与贡献

遇到问题请提交 [Issue](https://github.com/KotoriInSky/Tsuzuri/issues)，并附上 LSPosed 日志、设备型号、系统版本和复现步骤。上传前请检查日志中是否有隐私内容。

欢迎提交 [Pull Request](https://github.com/KotoriInSky/Tsuzuri/pulls)，流程见 [CONTRIBUTING.md](CONTRIBUTING.md)。更新记录见 [CHANGELOG.md](CHANGELOG.md)。

## 开源项目

部分交互参考了魅族 Flyme。感谢以下开源项目，许可详情见 [THIRD-PARTY.md](THIRD-PARTY.md)。

- **框架**：[LSPosed](https://github.com/LSPosed/LSPosed)、[libxposed](https://github.com/libxposed)、[Kotlin](https://github.com/JetBrains/kotlin)、[ZXing](https://github.com/zxing/zxing)、[ONNX Runtime](https://github.com/microsoft/onnxruntime)、[PaddleOCR (PP-OCRv6)](https://github.com/PaddlePaddle/PaddleOCR)
- **界面**：[AndroidX 与 Jetpack Compose](https://github.com/androidx/androidx)、[Material Icons](https://github.com/google/material-design-icons)、[MiuiX](https://github.com/compose-miuix-ui/miuix)、[AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass)、[MaterialKolor](https://github.com/jordond/MaterialKolor)
- **内置代码与数据**：[libwebp](https://chromium.googlesource.com/webm/libwebp)、[tracking_number_data](https://github.com/jkeen/tracking_number_data)、[oembed](https://github.com/iamcal/oembed)、[tracking-query-params-registry](https://github.com/mpchadwick/tracking-query-params-registry)、[Public Suffix List](https://publicsuffix.org/list/)
- **链接解析参考**：[astrbot_plugin_parser](https://github.com/Zhalslar/astrbot_plugin_parser)、[nonebot-plugin-parser-lite](https://github.com/sokoko-org/nonebot-plugin-parser-lite)、[nonebot-plugin-parser](https://github.com/fllesser/nonebot-plugin-parser)、[ParseHub](https://github.com/z-mio/ParseHub)、[FxEmbed](https://github.com/FxEmbed/FxEmbed)、[parse-video](https://github.com/wujunwei928/parse-video)、[lux](https://github.com/iawia002/lux)、[metascraper](https://github.com/microlinkhq/metascraper)、[besticon](https://github.com/mat/besticon)、[yt-dlp](https://github.com/yt-dlp/yt-dlp)、[Gopeed-Extensions](https://github.com/ikooc/Gopeed-Extensions)、[JxPan](https://github.com/ByLsPro/JxPan)、[LanZouCloud-API](https://github.com/zaxtyson/LanZouCloud-API)
- **设计与格式参考**：[HyperCeiler](https://github.com/ReChronoRain/HyperCeiler)、[HyperIsland](https://github.com/1812z/HyperIsland)、[HyperCopy](https://github.com/1812z/HyperCopy)
