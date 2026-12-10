# 阅构 Reflow｜Android 开源技术选型表

审查日期：2026-12-07。范围：源码、项目官方文档、发布制品及许可证；未编译、未接入、未在手机跑样本。以下是选型判断，不是对中文解析准确率、内存或性能的实测保证。**直接复用**指在限定用途内可选用正式 API／制品，不是本轮已经安装；**验证后复用**指列明的阻断项通过才纳入；**仅参考**是工程取舍，并非许可证禁止复用；**自主开发**仅指产品特有判断与交互，不是重写 PDF 或 EPUB 解析器。

## 功能模块选型

| 阅构模块 | 结论 | 采用范围与不采用范围 |
|---|---|---|
| PDF 原页展示 | **直接复用**｜Android `PdfRenderer` | API 21 起可按页渲染位图，适合做核对依据，不附带阅读 UI，不产生富文本。`Page.getTextContents()` 在 Android 标准平台 API 35 引入，是可选提取基线，不能假定所有旧系统都有，几何顺序也不等于语义顺序。[Android 原页 API](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer) · [Page API](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer.Page) |
| 文字型 PDF 的文字、页号、位置 | **验证后复用**｜PdfBox-Android | 可获得文字与位置，适合作为原材料，而非中文重排成品。先对中文有无正确字符映射、双栏、旋转／裁剪页、跨页表格与大文件进行对照，再决定是否承担旧移植版的维护。 |
| PDF 语义重排、段落回到原页、横竖屏回位 | **自主开发** | 库可提供页号、位置或 EPUB Locator；哪些文字属于同一段、哪一行金额属于哪个条目、不能可靠解析时如何提示、旋转或返回是否仍在原位置，均不是现成的跨格式合同。保留页级定位作为可靠下限。 |
| EPUB 2/3 解析与阅读 | **直接复用（满足 SDK 门槛时）**｜Readium Kotlin Toolkit | `readium-shared`、`readium-streamer`、`readium-navigator` 是面向 Android 的发布模块，可用现成 EPUB 导航和 Locator；不把 PDF 适配器、DRM 和示例 App 整包当免费通用依赖。 |
| Markdown 渲染 | **验证后复用**｜Markwon | `core` 可直接依赖；按需选表格等扩展。它把 Markdown 呈现到 Android TextView，不负责 PDF/Office 解析或跨视图位置对应。若采用 Compose，先比较嵌入 TextView 和原生 Compose 渲染的选择、长文与无障碍。 |
| HTML 解析与清理 | **直接复用**｜jsoup | 解析本地 HTML 为 DOM、按 Safelist 清理标记。不是 CSS 布局、浏览器、通用正文提取或 Android 富文本渲染器；外部资源是否加载由阅构控制。 |
| 扫描页／图片中文字和位置 | **验证后复用**｜PaddleOCR Android SDK | 取移动端检测与识别，不照搬桌面完整文档理解管线；在中文数字、单位、阅读顺序、低内存机及离线模型包体通过验证后再选。 |
| DOCX／XLSX／PPTX | **仅参考（官方 JVM 包作 Android 默认依赖）**｜Apache POI | 适合参考 OOXML 对象模型，或在桌面核对样本；若一定要在移动端读取复杂 Office，再评估专门 Android 移植。对只需 DOCX 标题、段落和简单表格的场景，限定子集的轻量读取更合适，但不承诺 Word 原版分页。 |
| 同类 Android 应用体验 | **仅参考**｜Artefact | 有完整 Kotlin/Compose 应用及 Rust 引擎、Office 查看流程，但发布 APK 不等于发布 Android 文档 SDK。 |

## 五个专项库：版本、源码和商用边界

| 项目、维护信号、主许可 | 可复核的源码与 Android 接入代价 | 更合适的替代或验收条件 |
|---|---|---|
| **Readium Kotlin Toolkit**｜[3.4.0，2026-09](https://github.com/readium/kotlin-toolkit/releases/tag/3.4.0)，活跃；[BSD-3-Clause](https://github.com/readium/kotlin-toolkit/blob/3.4.0/LICENSE) | [固定版 README](https://github.com/readium/kotlin-toolkit/tree/3.4.0)列出 minSdk 24、compileSdk 37，并要求 core library desugaring。Kotlin 原生，集成中等；[EpubNavigatorFragment](https://github.com/readium/kotlin-toolkit/blob/3.4.0/readium/navigator/src/main/java/org/readium/r2/navigator/epub/EpubNavigatorFragment.kt)处理电子书导航，[Locator](https://github.com/readium/kotlin-toolkit/blob/3.4.0/readium/shared/src/main/java/org/readium/r2/shared/publication/Locator.kt)记录书内位置。可重排 EPUB 与固定版式 EPUB 须区分。 | 只为 PDF 原页不必引入 Readium；[PDF 指南](https://github.com/readium/kotlin-toolkit/blob/3.4.0/docs/guides/pdf.md)明确依赖外部引擎，有开源或商业适配器。工具包 BSD 不覆盖商业引擎或 DRM 服务。 |
| **Markwon**｜[4.6.2，2021-02](https://github.com/noties/Markwon/releases/tag/v4.6.2)，稳定版长期未更新，不等于已弃用；Apache-2.0 | [Markwon.java](https://github.com/noties/Markwon/blob/v4.6.2/markwon-core/src/main/java/io/noties/markwon/Markwon.java)将解析与展示区分开；[core 构建](https://github.com/noties/Markwon/blob/v4.6.2/markwon-core/build.gradle)依赖 CommonMark。成熟 TextView 页面接入较低；插件、长表、跨页锚点和选择行为不能由 core 一项担保。 | 只要 Markdown 语法树，优先更小的 [commonmark-java](https://github.com/commonmark/commonmark-java)；若产品确定使用 Compose，可对比 [multiplatform-markdown-renderer](https://github.com/mikepenz/multiplatform-markdown-renderer)，不要为尚未确定的 UI 技术提前换库。 |
| **jsoup**｜[1.24.1，2026-11](https://github.com/jhy/jsoup/releases/tag/jsoup-1.24.1)，活跃；[MIT](https://jsoup.org/license) | Kotlin 可调用 Java JAR；[官方 Android 说明](https://github.com/jhy/jsoup/tree/jsoup-1.24.1#android-support)要求注意含 NIO 的 core library desugaring。[Cleaner](https://github.com/jhy/jsoup/blob/jsoup-1.24.1/src/main/java/org/jsoup/safety/Cleaner.java)依据允许清单复制保留的 DOM，不计算 CSS。接入低。 | 若任务是忠实显示 HTML/CSS 原貌，应比较系统 WebView；若任务是清理离线 HTML 再套统一阅读样式，jsoup 更适配。两者不是同一层的替代。 |
| **PaddleOCR**｜[3.8.0，2026-12](https://github.com/PaddlePaddle/PaddleOCR/releases/tag/v3.8.0)，活跃；主项目 Apache-2.0 | 当前版不是只有旧 Paddle Lite Demo。[官方 Android 部署](https://github.com/PaddlePaddle/PaddleOCR/blob/v3.8.0/docs/version3.x/inference_deployment/cross_platform/android_deployment.md)明确有独立 `ppocr-sdk`、可构建 AAR，支持 PP-OCRv6 等 ONNX 模型；[SDK 构建清单](https://github.com/PaddlePaddle/PaddleOCR/blob/v3.8.0/deploy/ppocr-android/ppocr-sdk/build.gradle.kts)列 minSdk 26、ONNX Runtime Android、OpenCV、协程；本地 AAR 不自动带齐传递依赖。接入中高。 | 只做可选中文识字时，可用 [ML Kit 中文文字识别](https://developers.google.com/ml-kit/vision/text-recognition/v2/android)作工程基线，可选随包模型；它不是开源等价替代。OCR 不等于表格结构恢复；模型权重、运行时、字典分别按实际发布条款核对。 |
| **Apache POI**｜[Maven Central：6.0.0，2026-10](https://repo.maven.apache.org/maven2/org/apache/poi/poi/maven-metadata.xml)，上游活跃；[Apache-2.0](https://poi.apache.org/legal.html) | [6.0.0 源码](https://github.com/apache/poi/tree/REL_6_0_0)要求 Java 11+；`poi-ooxml` 的 [XWPFDocument](https://github.com/apache/poi/blob/REL_6_0_0/poi-ooxml/src/main/java/org/apache/poi/xwpf/usermodel/XWPFDocument.java)、XSSF、XSLF 分别处理 DOCX、XLSX、PPTX。是内容对象模型，不是 Android 排版引擎。[构建清单](https://github.com/apache/poi/blob/REL_6_0_0/poi-ooxml/build.gradle)包含 XMLBeans、Commons Compress 等。Kotlin 能调用 Java，并不能补齐 Android 缺少的 AWT。集成高。 | [poi-on-android](https://github.com/centic9/poi-on-android)是社区样例与 shaded JAR，样例 minSdk 26，明确有 AWT 限制：**验证后复用**，不是 Apache 的官方 Android 发行版。需逐项检验图片、合并单元格、公式缓存、低内存，而不是只验证能打开小文件。 |

**商用口径（适用整个表）：** 上表所列 MIT、BSD-3-Clause、Apache-2.0 主代码均可用于商业闭源应用，并非“免费即可不附声明”。MIT 保留版权及许可文本；BSD-3-Clause 另有不得借作者名义背书要求；Apache-2.0 分发须附许可证、保留适用声明及原有 NOTICE 的相关内容，修改过的文件须标示；其专利条款亦适用。以最终分发的依赖、原生二进制、模型、字体逐项核验，不将根项目许可证替代第三方授权。

## PDF 与同类应用：决定第一版的两项

**PdfBox-Android（TomRoush）。** [发布页](https://github.com/TomRoush/PdfBox-Android/releases/tag/v2.0.27.0)与 [Maven Central 元数据](https://repo.maven.apache.org/maven2/com/tom-roush/pdfbox-android/maven-metadata.xml)均指向 2.0.27.0（2023-01），基于上游 PDFBox 2.0.27；不能把 Apache PDFBox 后续发布当作该 Android 移植版已更新。维护信号偏弱。Kotlin 可调用其 Java Android 库；[项目说明](https://github.com/TomRoush/PdfBox-Android/tree/v2.0.27.0)要求初始化资源加载器，完整功能为 API 19+。[构建文件](https://github.com/TomRoush/PdfBox-Android/blob/v2.0.27.0/library/build.gradle)引入 Bouncy Castle，JPX 解码为可选依赖，缺少它可能跳过 JPEG 2000 图像。因此不能把抽字成功当作原页完整性证明。集成难度：抽字中等，可靠重排高。

源码证据：[PDFTextStripper.java](https://github.com/TomRoush/PdfBox-Android/blob/v2.0.27.0/library/src/main/java/com/tom_roush/pdfbox/text/PDFTextStripper.java) 的 `writeString` 可接收 `List<TextPosition>`，有当前页号和位置排序开关；默认不按位置排序。打开排序开关也不会自动恢复双栏、表格或脚注的逻辑关系。许可为 [Apache-2.0](https://github.com/TomRoush/PdfBox-Android/blob/v2.0.27.0/LICENSE.txt)，发行时同时检查 [NOTICE](https://github.com/TomRoush/PdfBox-Android/blob/v2.0.27.0/NOTICE.txt)。

**Artefact（本次匹配 Chethan616/Artefact，曾用名 ClearPDF）。** [v3.0.0-beta.12](https://github.com/Chethan616/Artefact/releases/tag/v3.0.0-beta.12) 于 2026-12-02 发布，近期活跃；交付的是按 ABI 与 universal 区分的 APK。[Android 构建](https://github.com/Chethan616/Artefact/blob/v3.0.0-beta.12/android/app/build.gradle.kts)使用 Android application 插件、Compose 和原生 Rust 构建；[引擎清单](https://github.com/Chethan616/Artefact/blob/v3.0.0-beta.12/engine/Cargo.toml)与 [Word 移动端源码](https://github.com/Chethan616/Artefact/blob/v3.0.0-beta.12/engine/mobile/src/word.rs)表明 Office/PDF 能力依赖多个引擎，不是一个可插入的“富文本 View”。**仅参考**其 PDF/Word/工作簿/幻灯片的打开和降级体验；若未来需要 Office 版面保真，可单独评估 [WordCraft](https://github.com/storytold/wordcraft)，而非把整套 App 当 SDK。根代码许可按作者为 **MIT OR Apache-2.0**，不是仅凭 GitHub 徽标判断；[NOTICE](https://github.com/Chethan616/Artefact/blob/v3.0.0-beta.12/NOTICE)另列上游补丁、字体等许可。不要把双许可套用到全部字形资源。
