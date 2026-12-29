# 墨知·共读：前情三层记忆的交互整合复核（2026-12-29）

基线：`ea277a16662a222e88fe94da34ca3c802d6cc6c3`，独立候选 `audit/companion-20261229-independent`。本轮只在独立工作树改动；保留详细长期资料与现有入口。以下为代码路径复核、已修复的反例以及新增回归断言；没有运行构建或真实模型，也没有声称实机通过。

## 入口 → 行为 → 用户反馈

| 实际入口 | 接线与范围 | 用户可观察的结果 | 代码依据 |
| --- | --- | --- | --- |
| 阅读页目录上方「本书伴读」→ 故事地图 → 预处理 | 只整理到当前实际阅读位置（而非历史最远处），亦可明确选择整本。确认前本地核对来源、缓存、任务模型、分批、章/字数与预计请求；跨章合卷按选项调用。 | 主面板说明预处理给聊天、段评带来的收益，确认框显示第几章前多少字、范围、已复用/待整理数量及模型；整本预处理明确含未读正文。 | `BookMapControls.BookMapPanel`、`BookMapWorker.preview/start`、`ChapterKnowledgeRepository.verifiedCompleteChapters` |
| 同一故事地图面板 | 去重的 WorkManager 唯一任务、按运行标记识别最近一次，按本次选择/正文修订和模型路由检查；已成功章纲/片段保存，暂停后可续跑；只将完整验证记录计入覆盖。 | 已完整/部分/旧版待重整/当前解锁章数分开；排队、运行、结束、暂停、未配置/失败本地检查及重查；有实际返回时显示调用、重试、Token 与估计速度。完成态不等同整书全覆盖；用户手改章纲部分覆盖保留提示。 | `BookMapControls`、`BookMapWorker`、`observeCoverage`、`MapRun` |
| 目录「大纲」 | 每章保留模型短摘要、长纲、事实与原句；旧章纲本地生成节选，不要求重跑。原有折叠/展开、导出、手写、生成/停止/重试、核对原文的唯一入口继续使用。 | 折叠保留短预览；展开显示完整简要回顾和详细大纲，旧版节选有明确标签，原文依据按原按钮展开；手写和生成前确认范围及请求估计。生成一次可得到短长摘要＋依据，网络重试不承诺零额外费用。 | `ReaderKnowledgeSheet`、`IndexedStoryChapter.shortOutline`、`KnowledgeGenerationPlan`、`ChapterKnowledgeCodec` |
| 回读、预处理后的首次阅读、跨章批次 | 只公开本章来源边界和批次末端坐标；不可见的完整纲要不进入页面或提示词。手写/生成/删除同时在数据层守卫，保护已有有效完整资料；跨批当前可看的是原句，不把后文解读显示成前情。 | 锁定状态与说明，读到对应位置解锁；当前禁用错误操作，原文核对仍可用，相关按钮不会因正常翻页消失；失效资料可重整。 | `KnowledgeSnapshot.lockedRecaps`、`ChapterKnowledgeRepository.isProtected`、`ChapterKnowledgePanel` |
| 阅读聊天（含主动查询前情） | 轻投影引导候选章，主模型按需调用 `read_story_memory` 的 overview/index/detail；缺章、失效、模糊命中回查原文，精确计数继续全文工具。轻投影不计模型调用。 | 对话过程卡显示「前情概览／查找线索／展开章纲」和具体章号/查询；本书伴读帮助解释自动检索，不另建索引按钮；暂时读取失败不等于线索不存在。 | `CompanionContextBuilder`、`ReaderToolset`、`ReadStoryMemoryTool`、`ToolCallSummary`、`StoryMemoryShelf` |
| 聊天扩展面板「剧情梗概」 | 显式操作确认，只以当前阅读位置为边界，即使通用防剧透关闭；自然短消息持久化，系统指令指导优先复用故事地图、按章补缺/分段概览并真正保存。重试/续答恢复必需工具及保存成功校验，旧快捷指令匹配兼容。 | 生成前写明范围、模型及按实际用量计费；聊天消息不再显示工具操作手册；保存到原有本书笔记，未保存报告失败，不假成功。 | `CompanionChatPane`、`PlotSummaryRequest`、`ReaderCompanionViewModel.sendWithRequiredTools/stream`、`SavePlotSummaryTool` |
| 段评设置 → 阅读资料预算 / 何时生成 / 单书设置 | 同一局部索引、短前情与原文线索用于目标段落；前瞻准备仍严格限定目标段落以前的资料。没有合适评论时可不发表；临时 I/O 失败不永久缓存，不因局部失败排除全文后备。 | 资料预算解释自动回查与用量；何时生成说明无评论也可能已产生模型用量；沿用提前生成、每日/每章额度、静音、书级覆盖及默认入口；不新增强制二次调用。 | `ProactiveAnnotationSettingsScreen`、`ProactiveAnnotationContextRepository`、`PreparedAnnotationContext`、`ProactiveAnnotationService` |
| 点句续聊、书库伴读 | 复用同一短上下文与工具链；书库工具绑定目标书读过的范围，查询同一前情和原文，不新增第二个聊天入口。 | 书库伴读说明按需查书/已读内容限制、复用前情、原文及书架整理需确认；原有回复引用与定位。 | `AnnotationDiscussionService`、`LibraryCompanionToolset`、`LibraryCompanionScreen` |
| 章节证据/人物资料定位 | 按书籍 ID 与本轮绑定代号验证位置事件。异步返回、切书或正文重新绑定后不可让旧坐标跳入新内容；旧预览许可清理，重查出现错误仅更新当前绑定。 | 核对原文仍是原有一步定位。切书不误跳、失败可重试；已保存角色反馈不冒到其他书。 | `ReaderKnowledgeViewModel`、`ReaderKnowledgeSheet` |
| AI 服务→模型职责／AI任务、用量页 | `CHAT`、`ANNOTATE` 可在模型职责各设模型与强度；`MAP`、`BAND`、`OUTLINE`、`CAST`、`DISCUSS`、`LIBRARY` 等按现有独立任务路由；BAND 未指定模型则继承 MAP。所有任务经 `MeteredClient` 记账，模型级/服务商级强度仅作继承。 | 现有名称与强度显示不改硬编码配置；分批提示解释同次短/长/依据整理及输出限制，实际网络重试用量另计。保持朝已配置的主模型/批处理偏好，不替换真机设置。人物提取提示复用完成项、不承诺未完成重试绝对免费。 | `AiServiceScreen`、`TaskSettings.RoleEffort`、`AiTask`、`AiClientFactory.taskRoute/forRole`、`UsageLedger` |

## 已确认反例及本轮针对性断言

- 先对整书预处理但尚未读完第一章：旧页面显示待生成，手写/删除可能影响预处理的完整纲要。现在只暴露锁坐标、禁止误覆盖；与批次后文关联的旧纲也受保护。增加 Repository 与 Compose 入口断言。
- 回读第 2 章但历史已读到第 40 章：旧「只整理已读」使用高水位。新许可独立记录现场范围，第 2 章前25字，整本选项仍覆盖完整书籍。增加 Compose 选择和参数断言。
- 核对原文异步返回时切书或重新绑定正文：旧无来源标识，新事件携带绑定版本。增加 ViewModel 异步与缓冲事件断言。
- 临时读文件异常：旧索引将对应章永远排除直到修订变化。新投影区分损坏和读取暂不可用，临时缺失不缓存；局部异常改查全范围，其他有效资料保留。增加相同 revision/stamp 的失败后恢复断言。
- 剧情快捷梗概技术指令外露、全局防剧透关闭时范围过宽、重试失去必需工具/保存校验。自然请求、显式当前范围、续答/重试恢复必需工具；测试了新版文案、旧版匹配与工具集纯逻辑。完整 VM 模型模拟与保存后重试仍需要执行验证。
- 短摘要曾只展示80字而长纲直显，完整短摘要用户看不到。沿用原 Compose 卡片，在展开内区分简要回顾、详细大纲与原文证据，旧纲标节选。增强既有折叠/展开断言；工具过程卡不裸露 mode 英文参数。

## 视觉与工程验收边界

沿用项目 Material3、ReaderPalette、现有章纲卡片/模型设置/AlertDialog、字体层级和间距。新增大纲内容按实际长度换行，无新固定高度长文本或自绘控件；新的范围和费用说明只放在相应面板或动作确认。保留原语义标签及按钮状态。静态核对中英资源：19 个新名称均有双语实现、格式占位一致、无重复名字、全部引用存在；`git diff --check` 通过。

未执行 Gradle、完整编译、Robolectric、模拟器/真机安装、模型请求或发布。本机实际提交内存不足，按朝「先详细审查、不急着编译」保留一次后续集中验证。优先运行 `ChapterKnowledgeRepositoryTest`、`ReaderKnowledgeViewModelTest`、`ReaderKnowledgeVisualTest`、`PlotSummaryRequestTest`、`ToolCallSummaryTest`、`ProactiveAnnotationContextTest`、`ProactiveAnnotationServiceTest`、`MapBatchTest`、`AiTaskTest`、以及前轮三层记忆 StoryMap/StoryIndex/ReadStoryMemory 工具断言。验证短/长章、缺章回退、回读与取消续跑、草稿和旧记录、无意外网络调用。实际 UI 须分别在320dp、大字体、暗色主题和真实读者触控以同一候选走查；当前仅源码，未许诺视觉验收或模型质量/性能实测。
