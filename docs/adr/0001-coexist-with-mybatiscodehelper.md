# 与 MyBatisCodeHelperPro 共存：关闭其 formatter，插件挂 Reformat Code

MBC 3.7.3 注册了 XML 的 `CustomFormattingModelBuilder`，并在 formatter 关闭时通过 `LanguageFormattingRestriction` 禁用整个 Mapper XML 的格式化；插件若再注册 `lang.formatter`，会与 MBC / MybatisX 形成三方竞争。因此决定：MBC 保留安装但 formatter 设为 `No formatter`；本插件不注册 `lang.formatter`、不绑定固定键位，而是挂到 IDEA 的 `ReformatCode` 动作上（`PostFormatProcessor` 或 `AnActionListener`，由 spike 决定）。这样 MBC 的补全、跳转、生成保留，快捷键自动继承用户 Keymap。

Status: proposed

## Decision（spike #4，2026-12-09 追加）

- **生产入口：`AnActionListener`**（订阅 `AnActionListener.TOPIC`，在动作派发层观察 `ReformatCode`）。`PostFormatProcessor` 不作为主入口，仅保留为未来可能的辅助后处理，且不进入生产注册。
- 依据见 `docs/research/spike-reformat-entry.md`（headless IC 2026.2.6 测试证据：`docs/research/evidence/reformat-entry-spike-test-output.txt`）。动作层先于 formatter 与 `LanguageFormattingRestriction`；post-format processor 只在格式化模型构建之后才被调用，restriction 拒绝格式化时会被整条绕开。该绕过路径未在装有 MBC 3.7.3 的机器上实测，属平台机制推理。
- **Consequences**：
  - 入口自己过滤 Mapper XML（root `<mapper>` 且有 namespace），非目标文件 no-op；只响应 `ReformatCode` 动作身份；动作层不使用 `FormatterUtil.isFormatterCalledExplicitly()`（实测在动作层读到 false，该标记属于格式化管线内）。
  - 失败兜底：若装了 MBC 3.7.3 的人工验证确认动作层也被抑制，按 spec #1 “Spike Before Implementation” 回退到 MBC `Plugin formatter`，本方案不进入 MVP。
  - MBC `No formatter` + restriction 对 post-format 路径的实际影响、MBC 动作与本插件动作并存时的派发顺序，仍需在装有 MBC 3.7.3 的 IDEA 2026.2 机器上人工确认（清单见研究文档第 7 节）。
