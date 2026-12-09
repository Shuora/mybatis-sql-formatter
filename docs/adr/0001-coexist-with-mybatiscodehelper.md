# 与 MyBatisCodeHelperPro 共存：关闭其 formatter，插件挂 Reformat Code

MBC 3.7.3 注册了 XML 的 `CustomFormattingModelBuilder`，并在 formatter 关闭时通过 `LanguageFormattingRestriction` 禁用整个 Mapper XML 的格式化；插件若再注册 `lang.formatter`，会与 MBC / MybatisX 形成三方竞争。因此决定：MBC 保留安装但 formatter 设为 `No formatter`；本插件不注册 `lang.formatter`、不绑定固定键位，而是挂到 IDEA 的 `ReformatCode` 动作上（`PostFormatProcessor` 或 `AnActionListener`，由 spike 决定）。这样 MBC 的补全、跳转、生成保留，快捷键自动继承用户 Keymap。

Status: proposed
