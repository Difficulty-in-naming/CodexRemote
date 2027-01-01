# CodexRemote（Codex 远程）

## 改完就提交并推送

仓库所有者已明确要求：仅在本项目中，每次完成代码、测试、配置或文档修改，检查通过后立即提交并推送到 GitHub，无需再次询问。若本次明确要求只读、暂不提交或暂不推送，按本次要求执行。

1. 开工前检查分支、暂存区和工作区。直接修改原工程，保留其他任务的改动；同一文件有混合修改时，只暂存本次的片段。
2. 按下文验证改动，检查待提交的文件清单和完整差异，运行 `git diff --cached --check`。这是公开仓库，不提交配对码、私钥、签名材料、真实聊天、原始日志、本机配置或构建产物。
3. 确认当前分支是 `main`，`origin` 指向 `Difficulty-in-naming/CodexRemote`，待推送到 `main` 的历史只包含本次提交。用中文概括改动并提交。iOS 按下节构建并推送，其他改动执行 `git push origin main`。若目标不符、存在无关提交或远端分叉，保留现场并说明阻塞原因，禁止强推。
4. 用 `git ls-remote origin refs/heads/main` 回读远端，与本次提交核对。交付时给出提交链接和验证结果。推送会触发 GitHub Actions 构建；只有明确要求发布时才打标签、签名或创建 Release。

## iOS 构建与推送

1. 修改 `ios/` 或明确要求构建 iOS 时，构建和 GitHub 推送都在美国 Mac 上执行。跨机使用 SSH 别名 `美国Mac`，沿用已绑定的原工程。开工和推送前执行 `git fetch origin`，核对 `origin/main` 和 `origin/codex/ai`。
2. 确认检出的就是待推送提交，用 Xcode 构建 `ios/CodexRemote.xcodeproj` 的 `CodexRemote` 方案，使用 Release 配置和真机 SDK（`iphoneos`）。GitHub Actions 的模拟器编译只作补充。美国 Mac 不可用或验证失败时，停止推送并说明原因。
3. 验证通过后在美国 Mac 执行 `git push --atomic origin HEAD:refs/heads/main HEAD:refs/heads/codex/ai`，再用 `git ls-remote origin refs/heads/main refs/heads/codex/ai` 确认两支都指向构建通过的提交。

## 开发和验证

- 手机通过电脑端转发消息，沿用原聊天和队列。通过 Codex App Server 发送、排队、撤回和响应授权，不直接写会话数据库，不通过分叉恢复续聊。发送结果不明时先核对记录，避免重复发送。
- 修改 `host/` 的通信协议时，同时检查 `android/` 和 `ios/` 的调用方及旧版本兼容性。保留配对确认、TLS 证书校验和独立的终端授权；`relay/` 只转发加密流量。
- 从仓库根目录运行受影响的测试：队列用 `python test_writer.py`，预测用 `python test_predictions.py`，连接用 `python test_connection.py`。移动端改动还要构建对应客户端并检查实际交互。其他测试和前置条件见 [README](README.md#开发和构建)。
- 只改文档或规则时，核对路径、命令和差异即可。必要检查失败或条件不足时，先说明未验证的部分和原因，不把未验证的修改当作已完成交付。
