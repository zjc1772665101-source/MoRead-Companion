# 墨知 · 共读

**一个能陪你读完长篇小说的 AI 阅读伙伴。**

读到某个熟悉的人物时，它可以想起几章以前发生的事；读到一句令人意外的话时，它也可能主动留下自己的看法。你可以顺着它的批注聊下去，也可以什么都不做，继续读书。

墨知 · 共读（MoRead Companion）基于 [墨知 MoRead](https://github.com/ovo066/MoRead) v1.6.0 开发。我想保留原版出色的 Android 阅读体验，让 AI 在此基础上拥有更完整的故事记忆，能够自然地参与阅读，而不只是回答问题。

<p align="center">
  <img src="docs/images/icon.png" width="96" alt="MoRead 图标" />
  <br/>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/License-GPL--3.0-blue" alt="GPL-3.0" />
  <img src="https://img.shields.io/badge/AI-BYOK-555" alt="自带模型服务" />
</p>

**[下载 Android 预览版 APK](https://github.com/zjc1772665101-source/MoRead-Companion/releases/download/v1.6.0-companion.12/MoRead-Companion-1.6.0-companion.12-vc101.apk)** · [版本说明及校验文件](https://github.com/zjc1772665101-source/MoRead-Companion/releases/tag/v1.6.0-companion.12)

[使用指南](COMPANION.md) · [功能与设计细节](README.zh-CN.md) · [原版项目](https://github.com/ovo066/MoRead)

## 为什么做这个分支？

原版墨知已经是一款相当完整的 AI 阅读器。它支持本地电子书、精细排版、角色伴读、段落评论、章节大纲、原文检索与防剧透。

但我在意的是长时间共读的体验：读到第五十章，还能不能聊起第三章的一处细节？AI 能不能在我真正读到某句话时提出一个有意思的观点，而不是等我主动提问？如果我看书很快，它能不能提前做好准备？

这些就是这个分支想解决的问题。

## 相比原版，改进了什么？

### 更完整的故事记忆

新增 **故事地图**，逐章提炼剧情、人物变化、事件、线索及原文位置。长篇作品使用分层摘要组织已经读过的全部章节，而不是只保留少量命中的片段。

需要更多细节时，AI 可以根据人物、事件和关键词定位相关章节，再回到原文寻找依据。即使小说很长，也不必在每次聊天时重新发送整本书。

### 主动而有分寸的共读

新增 **读到再聊**。在你停留的句子旁适时呈现已有批注；开启即兴模式后，AI 还可以根据眼前的内容判断是否值得主动开口。你可以从这条批注继续对话，不必重新向 AI 解释自己读到了哪里。

它可以评论一个人物的行为、提出猜测、表达不同意见，也可以选择保持沉默。主动频率、每日额度和批注密度均可调整。

### 阅读之前就做好准备

故事地图支持按已读进度整理，也可以由你选择预处理整本书。处理过程逐章保存，暂停后可继续，不需要从头开始。

原版已经支持章节预生成，本分支提供了更丰富的共读预设，并让预生成和故事记忆配合起来。你翻到下一章时，相关内容可以提前准备。

### 知道得多，不等于说得多

预处理时可以了解全书，但开启防剧透后，共读上下文仍受当前阅读位置限制。即使已经读完，重新翻回前面，也按回读位置提供上下文。

希望它能像一个已经读过这本书，却尊重你阅读进度的朋友。

## 立即开始

1. 从 [Release](https://github.com/zjc1772665101-source/MoRead-Companion/releases/tag/v1.6.0-companion.12) 下载并安装 APK，手机上的名称为「墨汁 · 共读」。它拥有独立包名，可与原版并存。
2. 导入一本 TXT 或 EPUB 电子书，配置自己的 AI 服务。
3. 在阅读页打开 **目录 → 大纲 → 故事地图**，按需整理已读或预处理整本。
4. 在 AI 主动行为设置中开启随读段评与「读到再聊」，根据喜好调整频率。

仓库还提供一篇原创的[八章试读短文《空铃》](docs/companion-demo.txt)。你可以用它体验跨章记忆、句级批注和防剧透。

详细配置路径见[使用指南](COMPANION.md)。

已安装本仓库正式签名预览版的读者可在「关于与诊断 → 应用更新」检查更新。若此前装过不同签名的共读 Debug 测试包，Android 不允许直接覆盖，请先确认个人数据能够备份恢复，不要直接卸载。

## 从源码构建

需要 JDK 21、Android SDK 37 和 Build Tools 37.0.0。在 Windows 项目根目录执行：

```powershell
.\gradlew.bat :app:assembleDebug
```

构建完成的 APK 位于 `app/build/outputs/apk/debug/`。最低系统版本为 Android 8.0（API 26），包名为 `com.mozhi.reader.companion`。首次构建需要访问 Google Maven 与 Maven Central。

## 关于隐私和使用成本

书籍由你自行导入，AI 功能使用你配置的模型服务。整书预处理会在确认范围后向该服务发送相应正文；生成摘要、检索和主动伴读可能产生模型调用费用。无需使用时可以关闭 AI 功能，继续本地阅读。

## 项目状态

当前预览版为 `1.6.0-companion.12`。新增通用 ACP 连接管理与自由聊天、单书 ACP 伴读（智能体全局默认参数同步、仅对本书生效覆盖开关、纯本地防剧透单书记忆召回、受控动态书籍回查与防剧透复核）、跨书/书库 ACP 伴读（按轮独立会话、仅取重点书已读证据、与自由聊天严格隔离），并随仓附带自托管轻量 `acp-bridge` 源码与部署模板。详见[任务与用量指南](docs/ai-task-usage.md)和[功能与设计细节](README.zh-CN.md)。长篇记忆质量、模型表现和耗电会因设备与服务商而异。

## 致谢与许可

感谢 [ovo066/MoRead](https://github.com/ovo066/MoRead) 的作者与所有贡献者。本项目是其独立派生版本，阅读器及基础 AI 能力来自原版，共读增强功能在此基础上开发。

本项目沿用 [GPL-3.0](LICENSE) 许可，第三方组件见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
