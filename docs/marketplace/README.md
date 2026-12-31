# JetBrains Marketplace 上架配置与流程

本目录记录 **Mybatis SQL Formatter** 发布到 JetBrains Marketplace 所需的配置、材料与操作步骤。官方要求摘要见 `../marketplace-pages/approval-guidelines.md`、`../marketplace-pages/uploading-a-new-plugin.md`，完整官方文档源码在 `../marketplace-docs/` 与 `../intellij-sdk-docs/`（两者未入库，见根目录 `.gitignore`）。

## 当前已配置

- 插件描述符：`src/main/resources/META-INF/plugin.xml` 与 `build.gradle.kts` 已同步英文描述、Requirements / Privacy 说明、完整 change-notes、vendor 信息。
- 图标：`src/main/resources/META-INF/pluginIcon.svg`（及 `pluginIcon_dark.svg`），40×40 SVG，原创图形。
- 版本 / 兼容性：`0.6.0`，`since-build=181`（IntelliJ IDEA 2018.1+ Community / Ultimate，单产物覆盖 181–262+），`com.intellij.database` 为可选依赖。
- Gradle 发布配置：`build.gradle.kts` 的 `intellijPlatform.publishing` / `intellijPlatform.signing` 从环境变量读取凭据，不提交任何密钥：
  - `PUBLISH_TOKEN`：Marketplace 的个人访问令牌。
  - `CERTIFICATE_CHAIN` / `PRIVATE_KEY` / `PRIVATE_KEY_PASSWORD`：`signPlugin` 的证书链、私钥与私钥密码。
  - `zipSigner()` 已加入 `build.gradle.kts` 依赖，Marketplace ZIP Signer 可离线使用。
- 包体：当前 zip 约 358 KB（上限 400 MB），仅包含插件自身 jar。
- 列表文案：见 `listing.md`。
- 许可证：根目录 `LICENSE` 为 Apache License 2.0；Marketplace 选择开源协议并填写仓库 URL。
- 隐私说明：`PRIVACY.md`。
- Vendor 信息：`Shuora` / `https://github.com/Shuora` / `zhuang.shuo@qq.com`（`gradle.properties` 的 `marketplaceVendorEmail`）。
- 自动构建校验：`./gradlew buildPlugin` 生成未签名包；`./gradlew signPlugin` 在配置好签名环境变量后生成 `*-signed.zip`。

## 上传前仍需人工完成

以下项目需要你本人在 Marketplace 网页端确认：

1. **EEA 消费者声明**：上传时必须声明 Trader / Non-trader；个人免费插件通常可声明 Non-trader，但需你本人判断（参考 `../marketplace-docs/topics/legal-agreements-policies/trader-status.topic`）。
2. **JetBrains 账号与首次手动上传**：首个版本必须在 `https://plugins.jetbrains.com/author/me` 的 *Upload plugin* 页面手动上传已签名 zip；之后才能用 `publishPlugin`。
3. **截图（可选但推荐）**：1280×800 的清晰真实截图，展示 Reformat Code 前后或 IDEA Code Style 效果；本仓库目前无真实 GUI 截图，未伪造截图。
4. **再次运行 Plugin Verifier**：上传前在 0.6.0 产物上跑一遍 `./gradlew verifyPlugin`（旧版 181/201/211/221 + 本地配置的 IC / IU 2026.2.6）。

## 签名密钥准备（只在本机保存，切勿提交）

官方流程（`docs/intellij-sdk-docs/topics/basics/plugin_signing.md`）：

```bash
mkdir -p ~/.config/msf-marketplace && chmod 700 ~/.config/msf-marketplace
cd ~/.config/msf-marketplace

# 1. 生成加密 RSA 私钥（按提示输入私钥密码）
openssl genpkey -aes-256-cbc -algorithm RSA \
  -out private_encrypted.pem -pkeyopt rsa_keygen_bits:4096

# 2. 转为 RSA PEM 形式（signPlugin.privateKey 使用此文件）
openssl rsa -in private_encrypted.pem -out private.pem

# 3. 生成自签名证书链
openssl req -key private.pem -new -x509 -days 3650 -out chain.crt \
  -subj "/CN=Shuora"

chmod 600 private.pem private_encrypted.pem
```

或直接运行仓库脚本 `scripts/marketplace/generate-signing-key.sh`（默认输出到 `~/.config/msf-marketplace/`）。

构建环境（本机或 CI）设置环境变量；多行 PEM 推荐 Base64 编码，Gradle 插件会自动识别并解码：

```bash
export CERTIFICATE_CHAIN="$(base64 -w0 ~/.config/msf-marketplace/chain.crt)"
export PRIVATE_KEY="$(base64 -w0 ~/.config/msf-marketplace/private.pem)"
# 按上方步骤生成的 private.pem 是未加密 RSA PEM，PRIVATE_KEY_PASSWORD 可省略；
# 仅当使用加密私钥时设置它。
# export PRIVATE_KEY_PASSWORD='<私钥密码>'
# 首次手动上传后，在 https://plugins.jetbrains.com/author/me/tokens 生成 permanent token
export PUBLISH_TOKEN='perm:...'
```

## 构建、签名与发布

```bash
export JAVA_HOME=/home/shuora/.jdks/jdk-25.0.5.1+2

./gradlew test verifyPlugin --offline    # 发布前闸门
./gradlew signPlugin --offline           # 产物：build/distributions/mybatis-sql-formatter-0.5.0-signed.zip
# verifyPluginSignature 不解码 Base64，验证时把证书换成原始 PEM：
CERTIFICATE_CHAIN="$(cat ~/.config/msf-marketplace/chain.crt)" ./gradlew verifyPluginSignature --offline
./gradlew publishPlugin              # 仅首次手动上传之后使用；会自动先执行 signPlugin（不能加 --offline，否则任务会被跳过）
```

- 首次上传：在 Marketplace 页面选择 vendor profile、接受 Developer Agreement、填写 `listing.md` 中的字段并上传 `*-signed.zip`。
- 后续发版：先递增 `gradle.properties` 的 `version` / `pluginVersion`（Marketplace 拒绝重复版本号），再跑 `publishPlugin`；自动发布使用 `PUBLISH_TOKEN`，不要提交 token 或私钥。
- 默认发布到 Stable 频道；如需 Alpha/Beta/EAP，在 Marketplace 或 Gradle `channels` 配置自定义 release channel。
- 发布后等待 JetBrains 自动审核与人工审核（官方说明通常 3–4 个工作日，不保证时限）。

## 本地预检命令

```bash
export JAVA_HOME=/home/shuora/.jdks/jdk-25.0.5.1+2
./gradlew buildPlugin --offline
# 检查产物结构与 patched plugin.xml
unzip -l build/distributions/mybatis-sql-formatter-0.5.0.zip
unzip -p build/distributions/mybatis-sql-formatter-0.5.0.zip \
  mybatis-sql-formatter/lib/mybatis-sql-formatter-0.5.0.jar > /tmp/plugin.jar
unzip -p /tmp/plugin.jar META-INF/plugin.xml | head -40
```