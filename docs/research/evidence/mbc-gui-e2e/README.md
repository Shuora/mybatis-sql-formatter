# issue #37 — MBC GUI E2E 证据（`docs/research/evidence/mbc-gui-e2e/`）

配套文档：`docs/research/mbc-coexistence-e2e.md` §9。本目录是在 Xvfb 上启动的
**真实 IDEA Ultimate 2026.2.6 窗口**里采集的，不是 headless 平台测试截图。

## 证据清单

| 文件 | 内容 |
| --- | --- |
| `manifest.txt` | 环境、版本、MBC 状态口径、Pro 跳过声明、格式化与 golden 一致性结论 |
| `01-eua-dialog.png` | 首启 EUA 协议对话框（证明真实窗口已在 Xvfb 上起窗，而非 headless） |
| `02-main-frame.png` | 同意协议、数据共享、信任项目后的主框架；左侧 Project 树为样例工程 |
| `03-goto-file-popup.png` | Go to File（Ctrl+Shift+N）弹出的补全列表；MBC 图标行与样例 Mapper 同框 |
| `04a-editor-first-open-tooltip.png` | 首次打开未命中文件时的空编辑器 tooltip（过程记录，非格式化前后状态） |
| `04b-editor-opened-before-reformat.png` | `CoexistenceMapper.xml` 在 Reformat Code 之前的原始内容；右下角通知含 MBC 未激活与 SQL 方言未配置提示 |
| `05-editor-after-reformat.png` | Ctrl+Alt+L 之后；tooltip 显示 `Formatted 26 lines`；同时保留 IDE error 通知（对应 §9.5 两处 SEVERE） |
| `before-mapper.xml` | Reformat Code 之前磁盘上的 Mapper XML |
| `after-mapper.xml` | Ctrl+S 落盘后的 Mapper XML；与 golden `expected.xml`、`mbc-coexistence-basic.chain.xml` 逐字符一致 |
| `before-plain-beans.xml` / `after-plain-beans.xml` | 非 Mapper 的 Spring beans XML；Reformat Code 前后一致，未被本插件改写 |
| `before-after.diff` | `before-mapper.xml` → `after-mapper.xml` 整文件格式化 diff |
| `after-vs-golden.diff` | `after-mapper.xml` 对 golden `expected.xml` 的 diff；**空文件 = 逐字符一致** |
| `after-vs-chain.diff` | `after-mapper.xml` 对 IU 生产链 `mbc-coexistence-basic.chain.xml` 的 diff；**空文件 = 逐字符一致** |
| `idea-log-excerpt.txt` | `idea.log` 摘录：两插件装载记录、入口 listener 堆栈、两处 SEVERE 异常与进度指示器诊断 |

## 口径与未覆盖

- 采集本次证据时 MBC 为出厂默认 formatter 状态；`No formatter` 由一键脚本在复现时预置到
  `config/options/MyBatisCodeHelper.xml`， unattended Xvfb 会话未截取 Settings 下拉框本身。
- MBC Pro 的补全项、跳转解析、代码生成与激活：**按 2026-12-10 范围调整，本票不验证**，留给已授权环境自测。
- 本票未改生产代码；§9.5 两处 SEVERE 是 GUI 下才暴露的线程/进度指示器问题，不影响本次落盘结果，
  修复建议与影响面写在文档 §9.5。
