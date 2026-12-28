# 墨汁 · 共读 — 统一共读体验与文案适配需求文档

> 本文档为 `/grill-me-doc` 访谈沉淀的**活需求真相源**。状态标记：`Locked` 表示已由用户确认锁定；`Open` 表示待用户补充或后续确认。

---

## 1. Context & Immutable Boundaries（背景与不可变边界）

### 背景与目标
当前隔离分支 `companion/unified-book-companion`（基线 `v1.6.0-companion.1`，`4c05eab55da83decbc54f3ee70fcd51f67861139`）已将「本书 AI 索引」与「本书随读段评」合入统一的「本书共读」控制中心，但仍存在四类体验痛点：
1. 普通用户大多不配置 Embedding 模型，但界面中「语义搜索（可选增强）」与「AI 服务」旧卡片易制造“少配了功能”的困惑；
2. 故事地图前情目前黑盒存于 Room，用户无法直观按 Markdown 预览/复制/导出，也无法按章手改纠错或手写前情；
3. 「读到再聊 / 允许即兴 / 主动频率」藏在「伴读弹幕」深处，单书页多出冗余的「恢复默认开关」行；
4. 全应用多处文案与模型命名（如 `批量任务（cheap）` vs `轻量模型`、帮助弹窗、大纲说明、设置页副标题）尚未适配新功能。

### 不可变边界（严禁破坏）
- **分支与工作区**：仅在 `D:\Development\MoRead-Companion-unified` 的 `companion/unified-book-companion` 分支作业；不回旧工作区，不推主分支，不发正式 Release，不修改真机现用版本。
- **隐私与凭据**：不打开真实小说；严禁在代码、文档、日志或聊天中回显/打印 API Key 或任何凭据。
- **协议兼容**：严禁改动 `OpenAiResponsesClient.kt`，保留原生 OpenAI Responses `reasoning` 对象参数（Medium/High），不得恢复不兼容的 `reasoning_effort`。
- **零数据库迁移**：按章手改前情通过 `ChapterKnowledge` JSON 向后兼容字段实现，不引入破坏性 Room schema 变更。
- **实时阅读位置防剧透**：无论提前预处理整本、往回翻章节、按章手改，还是 Markdown 预览/复制/导出，所有出口必须严格受当前阅读进度边界（`ReadingScope` / `LiveReadingCursor`）约束，未读内容绝不提前暴露。

---

## 2. Scope & Phased Roadmap（范围与分期路线）

### Phase 1：需求对齐与文档定稿（进行中）
- 沉淀第 1–3 轮已锁定的 12 项核心决策到本文档；
- 收集用户待补充的其余所有改动诉求（见 `OQ-001`），全部对齐并锁定后再进入开发。

### Phase 2：一次性代码与文案改造（待 Phase 1 定稿授权后启动）
1. **故事地图 Markdown 前情视图 + 按章手改/手写**：
   - 在「本书共读 → 故事地图」与阅读器「大纲」页双入口提供「整本已读前情 Markdown 预览 / 复制 / 导出（SAF 保存 `.md` + FileProvider 分享，复用 `ConversationExport` 机制）」；
   - 阅读器「大纲」页每章支持手改梗概（未 AI 生成的已读章也可直接手写），标示「已手改」；
   - 批量整理跳过已手改且正文未变的章节，不覆盖用户编辑；仅在用户手动点该章「重新生成」时弹窗确认覆盖；
   - 手改后通过 `StoryLeaf.signature` 自动令受影响的旧 8 章合卷失效，立即可见于聊天、段评、点句续聊与检索。
2. **向量模糊搜索（需 Embedding 模型）与「AI 服务」统一口径**：
   - 保留「本书共读」底部的可选卡片不隐藏，改名「向量模糊搜索（需 Embedding 模型）」；
   - 写明“不配也不影响共读，日常共读已由故事地图 + 本地关键词搜索完成”；
   - 当未配置 Embedding 模型（`modelName == null`）时开关置灰并明确提示“未配置 Embedding 模型，无需理会”，不再允许拨开后弹计费确认框再报错；
   - 同步修正「AI 服务」页中 `ModelRole.EMBEDDING` 用途说明与底部 `EmbeddingLibraryStatusCard` 旧文案（告别“按书籍管理 AI 索引 / 请在书籍详情中选择需要语义检索的书”）。
3. **去冗余与「互动与生成方式」入口重组**：
   - 删除单书「本书共读」中多余的「恢复默认开关」行；将单书开关拨回与全局默认一致时自动清除单书开关覆盖、显示「跟随默认开关」；
   - 将「读到再聊 / 允许即兴 / 主动频率」从「伴读弹幕」提出来，并入「互动与生成方式」；「伴读弹幕」仅管理提示样式（不提示 / 内置提示 / 快速模型角色互动）；
   - 「读到再聊 / 允许即兴 / 主动频率」保持为全局项，并在单书「本书共读」页清晰展示当前生效状态且支持直达调整。
4. **全应用命名与旧文案通盘适配**：
   - `ModelRole.CHEAP` 全应用统一改叫 **「轻量 / 批量模型」**（彻底去掉英文 `cheap`），在「AI 服务」标明用途：故事地图整理、章节大纲、建议回复；主动段评未单独分配时也用它；
   - 修正「AI 主动行为」页副标题（告别“单本书可在书籍详情页单独设”，统一指向「本书共读」及阅读器目录「共读」入口）；
   - 全面更新随读段评与本书共读的帮助弹窗、`book_companion_global_scope_note`、阅读器「大纲」页说明弹窗与副标题；
   - 保持中英文字符串资源对齐与 `HardcodedTextRatchetTest`、`LocalizationResourceParityTest` 通过。
5. **用户补充改动项**：待 `OQ-001` 收齐后合入本阶段统一实施。

### Phase 3：精简验证与模拟器实测（待 Phase 2 完成后执行）
- 仅更新受改动的少量关键单元测试并验证通过；
- 编译 Debug APK（`:app:assembleDebug`）；
- 安装至 `Pixel_10_API_37` 模拟器，一次性安全写入用户真实模型配置并端到端手测走通。

### 非目标（Non-Goals）
- 不将底层 Room 分层故事地图替换为纯磁盘 `.md` 文件存储引擎；
- 不为本轮改动画蛇添足堆砌大量无关新测试；
- 不在本轮强制修复与本轮改动无关的基线遗留单测（如基线既有 `ProactiveAnnotationServiceTest` / `LocalizationResourcesTest`）；
- 不发正式签名 Release，不触碰真机数据。

---

## 3. Ubiquitous Language & Contracts（统一术语与契约）

| 统一术语 | 语义与范围 | 废弃/纠正的旧说法 |
| --- | --- | --- |
| **本书共读** | 单本书唯一的共读控制中心（书籍详情页唯一入口 + 阅读器目录头部「共读」胶囊直达） | 「本书 AI 索引」「单本书可在书籍详情页单独设」 |
| **故事地图** | 基于普通聊天/轻量模型的分层已读前情记忆（逐章整理 + 每 8 章合卷），供主聊天、自动段评、点句续聊、书内检索与大纲页共用 | 各自独立的“章节大纲”与“前情” |
| **轻量 / 批量模型** | 对应 `ModelRole.CHEAP`，用于故事地图整理、章节大纲、建议回复；主动段评未单独分配时回退使用 | 「批量任务」「cheap」「轻量模型」（两处叫法不一） |
| **向量模糊搜索（需 Embedding 模型）** | 可选增强能力，需单独配置 Embedding 模型用于跨词义模糊检索；未配置不影响共读 | 「语义搜索（可选增强）」「AI 索引」「全文索引」 |
| **互动与生成方式** | 合并段评生成时机（读完后 / 进入章节预生成 + 提前章数）与句级互动（读到再聊 / 允许即兴 / 主动频率）的统一配置区 | 将「读到再聊 / 即兴 / 频率」藏在「伴读弹幕」中 |
| **伴读弹幕** | 仅负责段评提示样式（不提示 / 内置提示 / 快速模型角色互动） | 混杂了读到再聊、即兴与主动频率 |

### 核心数据与行为契约
1. **按章手改保护契约（零 DB 迁移）**：
   - `ChapterKnowledge` 新增默认值字段 `userEdited: Boolean = false`（向后兼容历史 JSON）。
   - 允许对已读任意章节（含尚未 AI 生成的章节）保存用户手改/手写梗概，`entry.sourceEnd` 与 `entry.sourceHash` 仍绑定该章当前已读正文边界。
   - `ChapterKnowledgeCodec.visible()` 对 `userEdited == true` 且 `outline.isNotBlank()` 的记录放行（无需强制要求 AI 提取的 `summary` 原文引文数组非空），仍严格校验 `sourceRevision`、`sourceEnd` 与防剧透 `ReadingScope`。
   - `BookMapWorker` / `ChapterKnowledgeRepository.previewForMap()` / `verifiedCompleteChapters()` 遇到已核验的 `userEdited == true` 章节时跳过保护，不覆盖手改内容；仅用户在大纲页手动点该章「重新生成」并确认后，才由 AI 重写并清除 `userEdited`。
   - 任何手改变更 `outline` 后，因 `StoryMap.from()` 的 `signature` 含 `readableOutline`，原有含该章的 `StoryBand`（8 章合卷）在 `StoryMap.validBand()` 自动失效，立即回退到使用手改后的单章内容，绝不残留旧合卷信息。
2. **Markdown 导出与预览契约**：
   - 仅输出当前阅读进度已解锁的可见章节（严格防剧透，不泄露提前预处理的未读章节）。
   - 格式为可读 Markdown（书名标题、导出范围说明、按章号升序输出 `## 章节名`、标记「已手改」/「部分已读」状态与梗概正文；无已读前情时给出清晰空态提示）。
   - 支持页内预览、一键复制剪贴板、系统文件选择器保存 `.md`（SAF，无需存储权限）与系统分享 `.md`（FileProvider）。
3. **单书段评开关简化契约**：
   - 当单书开关被切换为与全局默认 `proactiveAnnotationsEnabled` 相同的值时，写入 `activation = null`（自动回归「跟随默认开关」）；不同时写入 `activation = next`（显示「仅改变本书，不影响其他书」）。不再展示多余的「恢复默认开关」独立行。

---

## 4. Architecture Decision Records / Decisions（决策记录）

| 编号 | 状态 | 决策摘要 | 依据与取舍 | 影响模块 |
| --- | --- | --- | --- | --- |
| **ADR-001** | `Locked` | 保留底层 Room 分层故事地图，新增整本已读前情 Markdown 预览/复制/导出，并支持按章手改/手写任意已读章 | 保留防剧透与长书 8 章合卷压缩能力，免除纯磁盘 `.md` 重构风险，同时满足用户直观可读、可改、可导出的 md 诉求 | `ChapterKnowledge.kt`, `ChapterKnowledgeRepository.kt`, `BookMapWorker.kt`, `ReaderKnowledgeSheet.kt`, `BookCompanionSections.kt` |
| **ADR-002** | `Locked` | Markdown 视图双入口互通（故事地图 + 阅读器大纲页），大纲页逐章支持手改并标「已手改」防批量覆盖 | 避免功能藏得太深，把“整本管理”与“单章阅读修订”自然打通 | `BookMapControls.kt`, `ReaderKnowledgeSheet.kt`, `ReaderKnowledgeViewModel.kt`, `BookCompanionViewModel.kt` |
| **ADR-003** | `Locked` | 保留可选向量搜索入口不隐藏，改名「向量模糊搜索（需 Embedding 模型）」；未配模型时开关置灰并人话说明无需理会 | 消除无 Embedding 用户的配置焦虑，同时避免点击开关弹计费框后再报错的拧巴流程 | `BookCompanionSections.kt`, `EmbeddingProgressTracker.kt`, `AiServiceScreen.kt`, `strings.xml` |
| **ADR-004** | `Locked` | 删除单书页多余的「恢复默认开关」行，拨回与全局一致即自动清除覆盖 | 减少视觉干扰与概念负担，参数覆盖仍保留「恢复默认段评参数」 | `ProactiveAnnotationSettingsScreen.kt`, `SettingsViewModel.kt`, `strings.xml` |
| **ADR-005** | `Locked` | 保留「故事地图」命名；将「读到再聊 / 允许即兴 / 主动频率」并入「互动与生成方式」；「伴读弹幕」仅管提示样式 | 让新加的句级主动伴读亮点回到主入口，消除文案与功能位置错位 | `ProactiveAnnotationSettingsScreen.kt`, `CompanionSettingsPages.kt`, `strings.xml` |
| **ADR-006** | `Locked` | 「读到再聊 / 允许即兴 / 主动频率」保持全局设置，在单书「本书共读」展示当前生效状态并支持直达调整 | 避免每本书重复配置与单书持久化膨胀，同时在单书页看清实际生效行为 | `ProactiveAnnotationSettingsScreen.kt`, `BookCompanionSections.kt` |
| **ADR-007** | `Locked` | 全应用将 `ModelRole.CHEAP` 统一改叫「轻量 / 批量模型」（去掉英文 `cheap`）并明确用途 | 消除「AI 服务」与「本书共读 / 故事地图」之间的术语割裂 | `AiServiceScreen.kt`, `ProactiveAnnotationSettingsScreen.kt`, `strings.xml`, `values-en/strings.xml` |
| **ADR-008** | `Locked` | 通盘修正全应用未适配新功能的旧文案（含「AI 主动行为」、帮助弹窗、「大纲」页说明、「AI 服务」底部状态卡等） | 统一用户心智，避免原版旧口径误导 | `strings.xml`, `values-en/strings.xml`, `AiServiceScreen.kt`, `ProactiveAnnotationSettingsScreen.kt`, `ReaderKnowledgeSheet.kt` |
| **ADR-009** | `Locked` | 验收采用精简验证档：先定稿改完，仅更新受改动关键单测 + 编 Debug 包 + 在模拟器一次性接入真实模型手测走通 | 贴合用户要求“不急着编译、不用过多不必要测试”，用真实模型实测保证核心体验 | 测试套件与 `Pixel_10_API_37` 模拟器验收流程 |

---

## 5. Open Questions & Risks（待补充事项与风险）

- **`OQ-001`（阻塞 Phase 2 开工）**：用户此前明确表示“我要说很多改动的，最后我们沟通好再改”，待用户审阅上述已锁定清单后，补充其余所有待改项（入口、功能精简、交互或文案意见）。
- **风险 R1（资源与棘轮测试约束）**：仓库存在 `HardcodedTextRatchetTest` 与 `LocalizationResourceParityTest`，新增用户可见文本须规范收入 `values/strings.xml` 与 `values-en/strings.xml`，禁止增加硬编码中文基线。
- **风险 R2（手改章节与原有核验链）**：`StoryMemoryShelf.isVerified()` 与 `ChapterKnowledgeCodec.visible()` 对 `sourceEnd` / `sourceHash` / `facts` 有严格校验；纯手写章（`summary` 为空、`userEdited = true`）必须走明确白名单分支且仍校验 `sourceRevision` / `sourceEnd` / `sourceHash`，不可放松防剧透边界。
- **风险 R3（真实模型凭据复用）**：如跨会话或重启导致先前收集的私密凭据不可用，进入 Phase 3 写入模拟器前须重新通过安全凭据通道获取，绝不要求用户在聊天明文发送。

---

## 6. Acceptance Criteria（验收标准）

### Phase 1（当前）
- 本文档落盘且覆盖全部已锁定决策与用户补充的新改动项，经用户明确确认可进入实施。

### Phase 2（代码完成后）
1. **Markdown 前情与手改**：在「本书共读 → 故事地图」与阅读器「大纲」页均可打开当前已读前情 Markdown 预览、复制、保存 `.md` 与分享；在大纲页手改或手写已读章节后标示「已手改」，跑故事地图批量整理不覆盖手改内容，往回翻或未读章节不剧透。
2. **向量模糊搜索与 AI 服务口径**：未配 Embedding 模型时，「本书共读」底部显示「向量模糊搜索（需 Embedding 模型）」且开关置灰并清晰提示无需理会；「AI 服务」页统一叫「轻量 / 批量模型」（无 `cheap` 字样）且底部旧“按书籍管理 AI 索引”文案已同步修正。
3. **入口与去冗余**：单书「本书共读」无「恢复默认开关」行（拨回与全局一致即自动显示跟随默认）；「读到再聊 / 允许即兴 / 主动频率」位于「互动与生成方式」中，单书页可见当前状态并可直达调整；「伴读弹幕」只管提示样式；全应用帮助弹窗与大纲说明已同步新口径。

### Phase 3（精简验证与真模型手测）
1. 受改动的少量关键单测及资源检查测试（`HardcodedTextRatchetTest`、`LocalizationResourceParityTest`、受影响控制中心/故事地图测试）通过；
2. `:app:assembleDebug` 成功打包并安装到 `Pixel_10_API_37` 模拟器；
3. 安全录入用户真实模型配置并测通连接，在模拟器上实测走通：故事地图预处理 → Markdown 预览/复制与按章手改 → 单书开关与互动设置 → 伴读聊天/段评调用真实模型。
