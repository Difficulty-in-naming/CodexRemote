# CodexRemote（Codex 远程）

## 改完就提交并推送

仓库所有者已明确要求：仅在本项目中，每次完成代码、测试、配置或文档修改，检查通过后立即提交并推送到 GitHub，无需再次询问。若本次明确要求只读、暂不提交或暂不推送，按本次要求执行。

1. 开工前检查分支、暂存区和工作区。直接修改原工程，保留其他任务的改动；同一文件有混合修改时，只暂存本次的片段。
2. 按下文验证改动，检查待提交的文件清单和完整差异，运行 `git diff --cached --check`。这是公开仓库，不提交配对码、私钥、签名材料、真实聊天、原始日志、本机配置或构建产物。
3. 确认当前分支是 `main`，`origin` 指向 `Difficulty-in-naming/CodexRemote`，待推送到 `main` 的历史只包含本次提交。用中文概括改动并提交。iOS 按下节构建并推送，其他改动执行 `git push origin main`。若目标不符、存在无关提交或远端分叉，保留现场并说明阻塞原因，禁止强推。
4. 用 `git ls-remote origin refs/heads/main` 回读远端，与本次提交核对。交付时给出提交链接和验证结果。除下节已授权的 iOS 签名与 Installer 分发外，只有明确要求发布时才签名、打标签或创建 GitHub Release。

## iOS 构建与推送

每次 iOS 真机构建成功后，直接签名并推送到 Installer，无需再次询问。此授权不包括上传 App Store Connect。

1. 修改 `ios/` 或明确要求构建 iOS 时，在美国 Mac 的原工程完成构建、签名和推送。跨机使用 SSH 别名 `美国Mac`。开工和推送前用 `git fetch origin main:refs/remotes/origin/main codex/ai:refs/remotes/origin/codex/ai` 显式更新并核对两支。
2. 先核对 Installer 上的版本，新包递增构建号。确认检出待推送提交后，用 Xcode 将 `ios/CodexRemote.xcodeproj` 的 `CodexRemote` 方案按 Release、真机 SDK（`iphoneos`）归档。GitHub Actions 的模拟器编译只作补充。
3. 沿用现有 Apple Distribution 签名和 Ad Hoc 描述文件，以 `release-testing` 导出 IPA。校验签名、描述文件、Bundle ID、版本和构建号。美国 Mac 不可用或验证失败时，停止推送并说明原因。
4. 执行 `git push --atomic origin HEAD:refs/heads/main HEAD:refs/heads/codex/ai`，再用 `git ls-remote origin refs/heads/main refs/heads/codex/ai` 确认两支都指向构建通过的提交。
5. 通过 Packsmith 将已验证的 Ad Hoc 包推送到 Installer。核对 iOS 安装页、安装清单和实际下载的 IPA 与本次构建一致，交付安装链接。推送结果不明时先查线上记录，避免重复发布。

## 开发和验证

- 手机通过电脑端转发消息，沿用原聊天和队列。通过 Codex App Server 发送、排队、撤回和响应授权，不直接写会话数据库，不通过分叉恢复续聊。发送结果不明时先核对记录，避免重复发送。
- 修改 `host/` 的通信协议时，同时检查 `android/` 和 `ios/` 的调用方及旧版本兼容性。保留配对确认、TLS 证书校验和独立的终端授权；`relay/` 只转发加密流量。
- 从仓库根目录运行受影响的测试：队列用 `python test_writer.py`，预测用 `python test_predictions.py`，连接用 `python test_connection.py`。移动端改动还要构建对应客户端并检查实际交互。其他测试和前置条件见 [README](README.md#开发和构建)。
- 只改文档或规则时，核对路径、命令和差异即可。必要检查失败或条件不足时，先说明未验证的部分和原因，不把未验证的修改当作已完成交付。
