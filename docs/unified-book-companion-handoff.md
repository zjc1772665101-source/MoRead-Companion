# 本书共读整合候选 · T3 接力清单

基线为正式发布 `v1.6.0-companion.1`（`4c05eab55da83decbc54f3ee70fcd51f67861139`）；候选 worktree 为 `D:/Development/MoRead-Companion-unified`，隔离分支 `companion/unified-book-companion`。已从交接提交 `77c03276409ea98dfaf842c72c8c49dbc6543ac8` 接续完成独立审查、打磨、构建、回归测试及 `Pixel_10_API_37` 模拟器实测；未修改原本地项目、发布签名或真机数据，未改动 `OpenAiResponsesClient.kt`（保留原生 OpenAI Responses `reasoning` 对象参数，未恢复不兼容的 `reasoning_effort`）。

## 本轮独立审查发现并修复
- **封闭绕过确认的语义索引开启入口**：伴读聊天页 `EmbeddingProgressCapsule` 在 `DISABLED` 状态不再渲染「启用」胶囊，且 `ReaderCompanionViewModel.retryEmbedding()` 拒绝在未开启时静默 `enable()`；可选语义搜索统一回到「本书共读」控制中心，启用与重建均须弹窗确认可能发送整本正文并计费。
- **段评失败恢复真实可用并唤醒调度器**：`ProactiveAnnotationJobDao` 新增 `observeRetryableFailedCount(bookId)`（仅统计可重试失败，排除 `invalid_paragraph_ledger`）；`BookCompanionViewModel` 在解除失败上限后调用 `ProactiveAnnotationScheduler.resumeBook(bookId)` 重新入队，且仅看最新一条任务不会再漏掉其他章节的可重试失败。
- **故事地图预处理扣除已缓存章节并补充取消检查**：`ChapterKnowledgeRepository.observeCoverage()` 补充 `ensureActive()` 与空记录早退，并新增 `verifiedCompleteChapters()`；`BookMapWorker.preview()` 返回已核验完成章节集合；`estimateBookMapWork()` 从预计发送字符量与调用上限中扣除已缓存章节，弹窗明确展示缓存跳过数、待整理数、预估上限与轻量模型名称。
- **点句续聊检索线索补齐**：`AnnotationDiscussionService` 将 `annotation.note`（用户划线想法/楼主观点）一并纳入 `storyMemoryShelf.forChat()` 查询词，与主聊天、自动段评共用同一份已读故事地图与防剧透范围。
- **书籍详情页唯一入口接入真实状态**：`BookDetailViewModel` 订阅 `chapterKnowledgeRepository.observeCoverage(bookId)`（异常降级 `null`、不阻断首屏）；`BookCompanionEntry` 显示实时的前情完成数与段评状态，已移除旧 `BookIndexCard` 玻璃卡死代码。
- **目录与控制中心原生视觉融合及窄屏适配**：阅读器目录弹层将「本书共读」收束为头部紧凑「共读」胶囊（不挤压目录首屏），「章节大纲」页保留单行「与本书共读共享前情 · 批量整理」跳转；控制中心中可选「语义搜索（可选增强）」改用与全页一致的素面 `MoReadSection` 卡片，并在段评开启但阅读批注显示关闭时提供一键「开启阅读批注显示」。
- **中英文资源化与硬编码基线收紧**：将新增界面文案及基线 `4c05eab55` 遗留的 6 处硬编码中文（`AnnotationDiscussionSheet.kt` 2 处、`AppUpdateUi.kt` 4 处）迁入 `values/strings.xml` 与 `values-en/strings.xml`，并更新 `hardcoded-han-baseline.txt`（4 个文件减少、0 个文件增加）。

## 已完成验证
- **Debug 构建**：`:app:assembleDebug` 成功，生成 `app/build/outputs/apk/debug/app-debug.apk`（56 MB，包名 `com.mozhi.reader.companion`）；Hilt 依赖注入与 Room SQL 编译通过。
- **核心非 Robolectric 单元测试**（均通过）：
  - `HardcodedTextRatchetTest`（2/2）
  - `LocalizationResourceParityTest`（2/2）
  - `AnnotationDiscussionServiceTest`（6/6）
  - `ProactiveAnnotationSchedulerTest`（8/8）
  - `ProactiveAnnotationSchedulerWorkerTest`（41/41，含显式恢复失败任务并跳过 `invalid_paragraph_ledger`）
  - `ProactiveAnnotationTimingSwitchTest`（4/4）
  - `StoryMapResumeTest`（2/2）、`StoryMapTest`（7/7）、`StoryMapDwellTest`（2/2）
  - `CompanionContextBuilderTest`（24/24）
  - `AnnotationSettingsPersistenceTest`（8/8）
  - `BookDetailLoadingTest`（3/3）
- **受影响 Robolectric / Compose / Room 回归测试**（移除失效的旧 `robo-platforms` 覆盖后全部通过）：
  - `ProactiveAnnotationSettingsScreenTest`（含 320dp 窄屏独立覆盖回归）
  - `BookCompanionIntegrationTest`（聊天页不渲染启用胶囊、详情页真实覆盖度、语义搜索确认框、多任务失败恢复与一键开启批注显示）
  - `ReaderKnowledgeVisualTest`（含缓存扣除估算与目录「共读」胶囊跳转）
  - `ChapterKnowledgeRepositoryTest`
  - `BookDetailVisualTest`、`BookDetailNavigationTest`
- **`Pixel_10_API_37` 模拟器实测（Android 17.0，`emulator-5554`，未触碰真机）**：
  - 安装 Debug APK 并导入原创试读短文《空铃》（`docs/companion-demo.txt`）；
  - 已核验中/英文目录弹层头部紧凑「共读 / Companion」胶囊不挤压首屏、「大纲」页单行共享入口且无第二套后台预处理控制器；
  - 已核验伴读聊天页默认关闭语义搜索时不显示绕过确认的「启用」胶囊；
  - 已核验设置「AI 与伴读 → AI 主动行为」显示「默认随读段评 · 单本书可单独开关」；
  - 已核验书籍详情页仅保留唯一入口「本书共读」（`前情 0/8 章 · 段评未开启`）；
  - 已核验中文版「本书共读」控制中心素面卡层级、未分配模型提示、单书主动段评开关覆盖与「恢复默认开关」、以及「语义搜索（可选增强）」点击弹确认框且取消后保持关闭；
  - 验证完成后保持 `Pixel_10_API_37` 模拟器运行并停留在中文「本书共读」控制中心，供直接检查体验。

## 已知基线问题与实际未验证项
- **基线 `4c05eab55` 遗留测试失败（本分支未改动对应源码，未放宽断言）**：
  - `ProactiveAnnotationServiceTest` 10 项失败：提示词断言仍匹配旧文案，且 mock 未 stub 基线 `7f39108` 引入的 `contextRepository.mapStamp(...)`（`git diff 4c05eab55..HEAD` 确认 `ProactiveAnnotationService.kt` 未修改）。
  - `LocalizationResourcesTest` 2 项失败：仍断言上游原版应用名「墨知 / MoRead」，而共读版已改名为「墨汁 · 共读 / MoRead Companion」。
  - `StageSynthTest > 全层配乐十秒渲染性能` 在模拟器并行负载下耗时 840 ms 抖动超时（1 项）。
  - 早先全量 `:app:testDebugUnitTest`（2591 项）运行时曾因原仓库 `D:/Development/MoRead-Companion/.git/companion-check/robo-platforms` 缺失导致 513 项报 `LocalDependencyResolver.java:50`；移除该外部覆盖后，上述与本分支相关的 Robolectric 测试套件已单独复跑通过。其余与本分支无关的 Robolectric 测试未再全量复跑。
- **未验证项**：
  - 未使用真实 API Key 跑在线模型调用、流式响应与端到端自动段评/故事地图联网压测；
  - 未做超大书 15 秒本地扫描资源上限的极限性能实测；
  - 未做深色模式实机逐屏检查、真机覆盖安装验证与正式签名 Release 打包；
  - 英文界面下仍有原有硬编码中文（如 `生成与用量`、`数量与额度`、`前文与上下文`），按 `docs/LOCALIZATION.md` 现状保留。

## 后续建议
- 经人工在 `Pixel_10_API_37` 模拟器确认体验后，可决定是否修复上述基线遗留的 `ProactiveAnnotationServiceTest` 与 `LocalizationResourcesTest` 断言、合入远端 `main` 的文档更新，以及是否与手机 Codex Responses 参数修复分支合并。
- 未完成真实联网体验与独立复核前，不发正式 Release、不替换手机现用版本。
