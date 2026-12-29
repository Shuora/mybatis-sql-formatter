# Marketplace 列表文案与上传字段

本文档是首次上传到 `https://plugins.jetbrains.com/author/me` 时可直接复制的填写稿；`plugin.xml` / `build.gradle.kts` 是插件包内实际生效的版本。

## 基本信息

| 字段 | 填写值 |
| --- | --- |
| Plugin name | `Mybatis SQL Formatter`（21 字符，≤ 30；不含 Plugin/IntelliJ/JetBrains） |
| Plugin XML ID | `io.github.shuora.mybatissqlformatter` |
| Vendor | `Shuora` |
| Vendor URL | `https://github.com/Shuora` |
| Vendor email | `zhuang.shuo@qq.com`（通过 `gradle.properties` 的 `marketplaceVendorEmail` 写入 `plugin.xml`） |
| 源码 / Support URL | `https://github.com/Shuora/mybatis-sql-formatter` |
| Issues URL | `https://github.com/Shuora/mybatis-sql-formatter/issues` |
| License | Apache-2.0（根目录 `LICENSE`，上传时选择 Open Source 并填写源码 URL） |
| 定价 | 建议 **Free**（当前无付费授权逻辑，未声明 `<product-descriptor>`） |
| 分类 | Code Tools（或 Developer Tools / Editor） |
| Tags 建议 | `mybatis`, `sql`, `xml`, `formatter`, `mapper`, `code-style`, `reformat` |
| 兼容产品 | 任何版本（含 Community）均可安装使用，无需 Ultimate 订阅；兼容产品与版本范围由 Marketplace 根据插件包自动展示；SQL 排版依赖可选的 Database Tools and SQL 插件（IntelliJ IDEA Ultimate、DataGrip、PyCharm Professional 等自带；缺失时只排 XML 层、SQL 原文保留） |
| 大小 | ~358 KB（上限 400 MB） |
| 广告 / 遥测 | 无 |

## 摘要（第一行英文）

```text
Formats an entire MyBatis Mapper XML file with IntelliJ IDEA's own XML and SQL code styles.
```

## Description（HTML，已与 plugin.xml / build.gradle.kts 同步）

```html
Formats an entire MyBatis Mapper XML file with IntelliJ IDEA's own XML and SQL code styles.
<br/>
Zero configuration: no plugin settings page, no extra shortcuts. The plugin hooks the standard
<i>Reformat Code</i> action and applies <i>Code Style | XML</i> to the tags and
<i>Code Style | SQL</i> to every SQL statement inside the mapper, using your current SQL dialect
and formatting settings.
<br/>
<b>Requirements:</b> works in any IntelliJ IDEA edition, including Community — no Ultimate
subscription is required to install the plugin or to format the XML layer. Formatting SQL
statements additionally uses the Database Tools and SQL plugin where available (bundled with
IntelliJ IDEA Ultimate, DataGrip, PyCharm Professional and other JetBrains IDEs that include
it); without it the plugin still formats the XML layer and leaves SQL text unchanged.
<br/>
<b>Privacy:</b> no telemetry, no network access, no data collection.
<br/>
<b>Support and source:</b> <a href="https://github.com/Shuora/mybatis-sql-formatter">GitHub repository</a>
```

## Change notes（0.5.0，英文开头）

```html
<ul>
    <li>0.5.0 - whole statements are now laid out by the platform SQL formatter (Code Style | SQL) as one unit: boundary tags travel as comment markers, clause tags (where / set / trim / foreach) contribute ghost SQL tokens, and tags are welded back at the columns the platform chose; the 0.4.x FROM/JOIN grid and Boundary Tag aligner remain only as the fallback when the platform formatter is unavailable or its output cannot be welded.</li>
</ul>
```

## 隐私说明（PRIVACY.md 链接）

`https://github.com/Shuora/mybatis-sql-formatter/blob/main/docs/marketplace/PRIVACY.md`。

要点：插件仅在用户触发 IntelliJ 的 Reformat Code 时本地读取并重排当前 Mapper XML；不发送网络请求、不采集遥测/个人数据、不读写数据库。

## 开源许可证链接

`https://github.com/Shuora/mybatis-sql-formatter/blob/main/LICENSE`（Apache License 2.0）。Marketplace 上传时 License 选择 Apache-2.0，并填写源码 URL `https://github.com/Shuora/mybatis-sql-formatter`。

## 截图建议

审批不强制普通插件提供截图，但建议上传 2–3 张 1280×800 的真实截图：

1. `Settings | Editor | Code Style | SQL` 配置界面与格式化后的 Mapper XML 并排；
2. 含 `<where>` / `<if>` / `<foreach>` / 派生表的真实语句格式化前后对比；
3. 插件管理器中插件图标与版本信息（验证 40×40 SVG 显示正常）。

不要伪造截图；建议在安装 0.5.0 的本机 IDEA 中实拍后再上传。

## 审核前自查

- [x] `marketplaceVendorEmail` 已填入 `zhuang.shuo@qq.com`，产物 `plugin.xml` 含 `<vendor email="...">`
- [x] 开源许可证 Apache-2.0 `LICENSE` 已加入仓库，链接可公开访问
- [ ] Trader / Non-trader 已在 Marketplace 表单声明
- [ ] `./gradlew test verifyPlugin --offline` 通过
- [ ] `./gradlew signPlugin --offline` 生成 `*-signed.zip`，且 `verifyPluginSignature` 通过
- [ ] 上传的是已签名包，版本号与 `gradle.properties` 一致（0.5.0）
- [ ] 若使用 Custom Release Channel，已明确只在对应频道发布