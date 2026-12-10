# 阅构 Reflow 市场调研报告｜第一轮

## 1. 市场与用户需求

**事实：已有需求，也已有强替代。** 美区 Google Play 页面显示 [ReadEra 为 5,000 万+ 下载](https://play.google.com/store/apps/details?id=org.readera&hl=en&gl=us)，[Acrobat Reader 为 5 亿+](https://play.google.com/store/apps/details?id=com.adobe.reader&hl=en&gl=us)。前者已经把多格式、离线、免注册和免费基础阅读放在一起；后者在 Android 上允许把 PDF 切到 Liquid Mode 并调整文字。两者都不是“中文重排且需核对原页”的市场规模证据。

| 候选用户 | 具体任务与现有替代 | 首轮判断 |
|---|---|---|
| 经常收到文字型 PDF 的中文专业资料读者：培训学员、需要读规范或操作手册的从业者 | 从聊天或文件管理器打开附件，路上连续读几页，偶尔确认一条限定条件、插图或页码；今天可以原页缩放、旋转或换电脑 | **优先。** 用每周任务频率和自带文件筛选，不以职业标签代替需求。以阅读为主，不做签批和正式审校 |
| 研究生、论文精读者 | 左右栏、公式、脚注和图表都要读对；桌面大屏、平板原页、标注工具是实在的替代 | 痛点强，但恰是最难可靠解析的一组。做压力测试，不作为首发承诺 |
| EPUB 小说读者、MD 笔记作者 | 前者要字体、书架与进度；后者要编辑、链接、同步，通常不需要“核对印刷原页” | 不宜起步。统一打开文件是便利，不足以让他们放弃既有书库或知识库 |

**机会判断：** [Adobe 的移动端技术要求](https://helpx.adobe.com/acrobat/mobile/get-started/technical-requirements.html)列出的 Liquid Mode 文档语言不含中文，并列出扫描件、复杂布局、密集表格、大于 10 MB 或超过 200 页等兼容限制。这是可核验的切口，不等于 Acrobat 不能打开中文 PDF，更不等于阅构已经能做好中文。没有足够证据估算这一细分的规模、留存、付费率或中国大陆分发成本。

## 2. 竞品与功能矩阵

**读表口径：** “支持”须区分打开原页、抽字、保留结构的富文本重排、作为附件四件事；“原文对照”特指同一份文档原貌与重排正文，不把双页摊开、两个文件或编辑器预览混为一谈。“未核实”不等于不支持。价格写模式，不把地区定价当通用价格。

| 指定竞品 | 实际支持的格式／解析与富文本 | 原文对照／横竖屏 | OCR／离线／收费 |
|---|---|---|---|
| [Inkleaf: PDF & Ebook Reader，iKite Labs](https://play.google.com/store/apps/details?id=com.kgroup.documentreader) **最直接对手** | 覆盖阅构计划的六种首批格式以及 Office 扩展格式、图片等；自述 PDF 智能单栏重排、清理断词页眉、重建表格，图纸表单保留原样 | **官方明确写着原页一键可达**。可调字号、行距与阅读宽度；是否能在横屏同步显示原页与对应段落、中文回位有多准，未核实 | 本地免账号，自述不用互联网；内置英/越语 OCR，中文未证实；Play 免费安装。不要与[同名 PDF 编辑器](https://play.google.com/store/apps/details?id=com.inkleaf)或[同名纯 EPUB 阅读器](https://play.google.com/store/apps/details?id=com.doandung2701.inkleaf)混淆 |
| [OmniText](https://play.google.com/store/apps/details?id=app.omnitext) | 按格式选择编辑器：MD 富文本或源码，HTML 等作代码，DOCX/ODT 富文本，XLSX/ODS 网格，PDF 原位置编辑/缩放；不等于把这些格式统一重排 | MD 两种表示；未证实同屏联动或横竖屏专用布局 | OCR 未核实；声明全本地、无账号广告、开源；Play 免费安装 |
| [KODEKS: PDF Reader](https://play.google.com/store/apps/details?id=com.kodeks.reader) | PDF 原页与手抄本风格重排；不能可靠解释的图表、扫描页可保留原貌 | **直接替代：可以切回原 PDF**；竖屏单页、横屏书籍双页，不能写成原页＋重排并列 | 声明内置英/土耳其语离线 OCR，不代表中文；本地免账号、无广告，Play 免费安装 |
| [Mdora](https://play.google.com/store/apps/details?id=com.theyourlist.mdora) | MD/TXT；Word、HTML、CSV、JSON 转 MD；Pro 增加有文字层 PDF、PPT、Excel、EPUB 转 MD；标题、表格、代码等预览 | **宽屏或横屏已能把源码与渲染并排**，Pro 可同步预览滚动；转换产物是一份新 MD，不等于左侧保留源 PDF 的分页、图注位置 | 本地、无账号、免费＋可选 Pro；PDF 转换限文字层，未证实扫描件 OCR |
| [MJ PDF](https://f-droid.org/en/packages/com.gitlab.mudlej.MjPdfReader/) | PDF 原页＋Text Mode。当前发行说明列出标题、图片、图表、字体与主题，不能简单归为“纯文本提取”；也未证明对所有文档都保真 | 有书籍式对页；非已证实的原页＋Text Mode 并排；旋转触发规则未核实 | 本地阅读，免费开源；文字层提取不等于 OCR，识别范围未核实 |
| [Markor](https://github.com/gsantner/markor) | 本地 MD、TXT、todo.txt 等；MD 可读渲染，有编辑/查看模式；导出 PDF 不等于导入 PDF 重排 | 核对的是标记源码与预览；未核实旋转自动双栏 | 未核实文档 OCR；离线，免费开源 |
| [Obsidian](https://help.obsidian.md/file-formats) | 以本地 MD 库为核心，源码/实时预览/阅读视图；可嵌入 PDF 等附件，不能据此认定内置 PDF→富文本重排 | 工作区与笔记视图不等于原文位置联动；Android 横竖屏自动对照未核实 | 核心 OCR 未核实，不把社区插件计入；本地离线，基础免费，[Sync/Publish 等另收费](https://obsidian.md/pricing) |
| [Joplin](https://joplinapp.org/help/apps/attachments/) | MD 笔记、渲染及文件附件；支持附件不等于通用文档阅读重排 | 笔记编辑/阅读，不等于原 PDF 对照；旋转双栏未核实 | [附件 OCR 在桌面执行](https://joplinapp.org/help/apps/ocr/)，移动端可同步识别数据；离线优先，附件离线可用性受下载设置影响；开源免费，[Cloud 可选订阅](https://joplinapp.org/plans/) |

**Inkleaf 单款已经覆盖多格式、本地重排和一键看原页；KODEKS 也有原页回退，Mdora 已有转换与双栏预览，Librera 已有离线重排。** 功能清单不足以立项。Inkleaf 的商店文案是其产品主张，不等于中文实测质量：第一轮真机对比应把它列为首要基线。

### 对照任务：核实原表中的 275 元

让读者从“样本 B，275 元”出发，在原表确认 275 是否确属 B 行，再回到发起查阅的段落。记录行列归属是否正确、来回耗时和返回后的落点。以下四种设计依据开发者的公开资料，实际落点和中文样本表现仍待真机对照。

- **Inkleaf** 声明可以一键回到原页。测试时要看打开后能否直接找到对应行，以及返回时能否接着读。[产品说明](https://play.google.com/store/apps/details?id=com.kgroup.documentreader)
- **OmniText** 根据格式选用不同查看器。在 PDF 中可直接放大原表，Markdown 则有源码与富文本表示。[官方仓库](https://github.com/hikashop-nicolas/omnitext)
- **KODEKS** 支持原页与手抄本模式切换，横屏可并列相邻两页。行列关系决定金额含义时，可用保留原表的页面核对。[产品说明](https://play.google.com/store/apps/details?id=com.kodeks.reader) · [开发者隐私说明](https://koremir.github.io/kodeks-privacy/)
- **Mdora** 将 PDF 转换为新 Markdown 文档。并排显示的是源码与预览，两边可能呈现同一个转换错误，金额归属仍须核对原 PDF。[官网](https://mdora.theyourlist.com/)

**补充：直接争夺同一次阅读任务的替代品。**

| Android 产品 | 格式、解析与富文本 | 原文对照与横竖屏 | OCR、离线、收费 |
|---|---|---|---|
| [Adobe Acrobat Reader](https://helpx.adobe.com/acrobat/mobile/view-manage-files/liquid-mode.html) | PDF 原页＋Liquid Mode，能调整字号、行距；中文不在官方重排语言清单内 | 原页/流式模式切换；未核实旋转自动同页联动双栏 | [移动端可 OCR 并编辑扫描文字，编辑需订阅](https://helpx.adobe.com/acrobat/mobile/edit-text-images/edit-scanned-files.html)，不同于 Liquid Mode；本地打开不证明离线重排；基础免费＋高级订阅 |
| [Librera Reader](https://github.com/foobnix/LibreraReader) | PDF、EPUB、DOC(X)、TXT、HTML 等；[离线 PDF→EPUB](https://librera.mobi/faq/convert-pdf-to-epub/)，与阅构最值得正面对比 | 保留 PDF 和生成的 EPUB，非已证实的同段并排；横竖屏联动未核实 | OCR 未核实；F-Droid 版无需网络；[官网](https://librera.mobi/)列免费含广告版与付费 Pro |
| [ReadEra](https://readera.org/en/book-reader) | PDF、DOC(X)、EPUB、TXT 等；可调整流式书籍排版，PDF 缩放不等于语义重排 | 支持横竖屏、两份文档分屏；不能据此推断同一 PDF 原页和重排段落联动 | OCR 未核实；离线，无广告、免注册基础版，另有 Premium |
| [KOReader](https://github.com/koreader/koreader) | PDF/DjVu 可用 K2pdfopt 重排，包括扫描页；EPUB、TXT、HTML 等可流排。扫描页视觉重排不等于生成结构化富文本 | 可读原页、启用重排；未核实按旋转进入同段双栏 | 不从扫描页重排推断全文 OCR；本地阅读，免费开源 |

## 3. 用户痛点：证据支持到哪一步？

| 可复核的体验证据 | 可以判断 | 不能据此判断 |
|---|---|---|
| [ReadAny #353](https://github.com/codedogQBY/ReadAny/issues/353)：标明 Android、中文环境和版本的应用内反馈称图文 PDF 整页显示字太小，并点名多看、微信读书作替代；[语阅 #150](https://github.com/inokoru/yuyue/issues/150)另有人希望本地转换且能切回原 PDF | 中文小屏场景有直接需求线索；下一轮必须拿用户实际在用的微信读书/多看比，不能只对标海外产品 | 后者是跨平台建议；两条反馈均非竞品官方功能证明，不能据此断言微信读书的处理位置、精度或价格 |
| [Librera #884](https://github.com/foobnix/LibreraReader/issues/884)：2022 年用户反映重排后图片被截、不知道怎么回到原 PDF；2025 年另一位报告重排出现空白。与此相对，[官方说明](https://librera.mobi/faq/convert-pdf-to-epub/)说会保留原 PDF，并生成 EPUB | “保留原文件”和“读者能在当前段落找回原文”是两件事。恢复动作本身有价值 | 不能断定最新版本必现，也不能证明用户愿意常开双栏 |
| [Librera #1240](https://github.com/foobnix/LibreraReader/issues/1240)：有人反映重排后目录所有标题指向第一页 | 文字可读不等于可导航。只比较截图会漏掉这类失败 | 一个问题记录不能代表普遍失效率 |
| [ReadEra 的 Android 评价](https://play.google.com/store/apps/details?id=org.readera&hl=en&gl=us)：一位用户赞赏可调字号、行距、记住位置且基础功能免费；另一位喜欢离线无广告，但反映笔记保存不可靠 | 舒适、续读与可靠性是用户能感知的结果；基础阅读已有免费参照 | 不能推出他们愿为 OCR 或新阅读器付费 |
| [Acrobat 的 Android 评价](https://play.google.com/store/apps/details?id=com.adobe.reader&hl=en&gl=us)：有读者表示 AI 元素和工具面板妨碍全屏阅读 | “打开即读”对部分人比增加工具更重要 | 不代表所有用户反对 AI |

**证据最强的是需要可读且可退回，不是需要横屏。** 目前未找到足够用户证据，证明手机读者想把一半宽度一直留给原页；这一点恰好应成为验证变量。

## 4. 差异化：把“双栏”改成“同一位置，两种看法”

- **窄屏：** 正常竖屏只显示正文；点段落或页码，临时看对应原页和位置，再返回原段。不要求在通勤时解锁旋转或反复找页。不要把“不能在竖屏查原页”做成限制。
- **宽屏：** 在足够宽且足够高的窗口提供原页在左、正文在右的可选联动；允许放大原页、暂时单栏。跳错位置时，宁愿显示可靠的页级来源，也不要假装精确到行。[Android 官方窗口指南](https://developer.android.com/develop/ui/compose/layouts/adaptive/use-window-size-classes)明确指出，常见横屏手机高度紧凑，两栏可能不实用；反过来，竖屏平板也可能放得下。
- **真正的差异：** 别人已能打开多格式、转成 EPUB、调整字体、显示双页乃至开两个文档。值得竞争的是**本地中文重排＋同一文档定位核对＋回到原处续读**。这不是已证明的独家能力，更不是仅靠界面就能守住的优势。若对手用“原页/阅读模式”切换已能同样快地核对，差异化即不成立。

## 5. MVP：先用最能证伪产品的格式

| 优先级 | 做什么 | 取舍理由 |
|---|---|---|
| P0，首批只承诺一种主格式 | **中文为主、横排、单栏、有可用文字层的 PDF**；从 Android“打开方式”/本地文件进入，离线即读；字号、行距、续读；段落显示来源页，一步查看对应原页并返回；图片、表格保留原页入口；扫描件/不可靠页面明确提示，退回原页 | PDF 同时具备“小屏难读”和“原页值得核对”的条件。只做 MD/TXT 虽容易成功，却验证不了项目核心。整份失败不应挡住原版阅读 |
| P0 实验项，不设为默认 | 在平板/展开屏试验联动双栏；手机比较临时原页、可选横屏双栏与传统缩放 | 只有对照任务明显更快、错误不增，才把双栏升级为主卖点 |
| P1，通过验证后 | 内容内搜索、目录、书签；按真实文件占比增补 DOCX 或 MD/TXT。DOCX 先验证“原版”以哪个应用的分页为准；MD/TXT 把原文定义为源文本，而非纸面 | 阅读进度、内容来源比扩展名数量更重要。若首批用户频繁需要查词定位，搜索应提前 |
| P2 / 不做 | 通用 HTML、EPUB、OCR、AI 理解、同步、编辑；XLSX/PPTX/图片更晚 | EPUB 原生可流排；HTML 涉及资源与隐私；扫描件无文字层；表格和幻灯片的空间关系本身就是内容。这些不是多加一个文件选择器选项 |

**下一轮验证建议（以下都是预设决策门槛，不是调研结果）：** 招募 12–15 位每周至少两次在 Android 上读此类文件的人，每人带 2 份可授权、已脱敏的近期文件，同时记录被排除的扫描件/复杂件占比。用同类但不同材料，交叉比较他们原用的阅读器（含微信读书等）、Inkleaf 的一键原页、Librera 离线重排，以及阅构的单栏回看和宽屏双栏。任务固定为连续读一节、核对一个数字或图注、返回刚才的段落；记录正确率、耗时、缩放次数、回位失败，按普通手机与大屏分开。不要只问“喜不喜欢双栏”。

建议继续投入的条件：在支持范围内的样本中，核对并回位的中位耗时比各自最佳替代低约 25%，正确率不下降，抽查不出现未提示的关键数字/否定词错漏；再看两周后是否有至少一半受试者主动用它打开另一份真实文件。小样本是筛选信号，不是市场推断。如果快的是单栏回看，只保留单栏卖点；如果可支持文件在目标人群手中很少、或更快却更容易核错，先缩小或停止项目。收费另验证：用真实买断报价测试意向，不将“愿意试用”计作购买；免费替代很强，首轮没有订阅成立的证据。

## 6. 风险与可行性

| 风险 | 为什么会伤害产品 | 上市前的判断标准 |
|---|---|---|
| PDF 顺序与语义 | [W3C 的 PDF 阅读顺序示例](https://www.w3.org/WAI/WCAG22/Techniques/pdf/PDF3)说明，错误的双栏顺序会把无关的行接在一起。中文还有断行、全半角标点、嵌入字体映射等问题；可复制不代表顺序正确 | 单栏、双栏、脚注、表格、无有效文字层分组比对；数字单位、否定词、行列归属单独抽查；不能可靠重排就展示原页 |
| 原文对照的真实性 | 文字重排后页数改变；页眉去除、合段、跨页会让两个滚动条看似同步却对错段。DOCX 并无对所有设备唯一的固定分页 | 同一段跨页、旋转、放大、退出再进都能回到同一来源；只能保证页级时就标页级，不承诺像素级还原 |
| 中低端机性能 | 原页和正文同时展示会争用内存。长文、超大图片、反复旋转可能让“打开即读”变成等待；[KOReader 的 Android 崩溃个案](https://github.com/koreader/koreader/issues/15666)说明值得专项验证，不是该产品总体稳定性结论 | 以低内存真机测首屏、翻页、后台恢复、旋转和大文件失败时是否仍可读原件；区分首次解析与再次打开的耗时；不要用桌面模拟器成绩作承诺 |
| 隐私与合规 | 培训材料、内部文档可能含敏感信息；“不上传原文件”不等于不外发正文片段、缩略图或日志。未来 OCR/AI 会改变用户预期 | 默认不需要账号，飞行模式完成主任务；清除最近记录和派生文件；不绕过加密或 DRM；若以后引入云处理，独立、逐次授权并讲清传输内容 |
| 商业与覆盖率 | 只做简单 PDF 可能覆盖太少；承诺复杂 PDF 又会承担大量逐文件失败与客服成本。免费替代压低付费空间 | 记录用户自带文件的可服务比例、替换原应用的行为与真实购买，不用下载量代替付费市场规模 |

**最终回答：** 值得做一次有停止条件的验证，不值得现在做九格式平台。第一版做离线中文文字型 PDF 的竖屏舒适阅读、一步核对原页、原位续读；大屏双栏做对照实验。凭什么区别于现有竞品？不是“我也能重排”，而是用户核对一个数字或图注后，不需要猜它从哪一页来，也不需要重新找阅读位置。只有在真实文件、真实 Android 设备上证明这件事更快且不更容易读错，它才是产品优势。
