# Codex 远程

在 Android 手机上接着电脑里的 Codex 聊天。出门前让电脑继续跑任务，手机上能看到进度、补一句要求，等回复完成再点通知回来。

[下载最新版本](https://github.com/Difficulty-in-naming/CodexRemote/releases/latest) · [构建记录](https://github.com/Difficulty-in-naming/CodexRemote/actions/workflows/build.yml) · [反馈问题](https://github.com/Difficulty-in-naming/CodexRemote/issues)

<p>
  <img src="docs/list.png" width="260" alt="按项目折叠的聊天列表，蓝点表示未读，转圈表示执行中">
  <img src="docs/fold.png" width="260" alt="聊天详情，完成后收起执行过程，保留最终回复和输入框">
</p>

这是独立的第三方工具。Android 是聊天客户端；Windows 和 Mac 上运行的是**连接程序**，需要本机可用的 Codex CLI 和已有的本地聊天记录。电脑需要保持开机、联网，连接窗口也要保持打开。

## 第一次使用

### 1. 下载手机版和一个电脑版

打开 [Releases](https://github.com/Difficulty-in-naming/CodexRemote/releases/latest)，在 **Assets** 展开下载。只需两个文件，不用下载 Source code，也不用从 Actions 下载未签名的 APK。

| 设备 | 选择的文件 | 怎么打开 |
| --- | --- | --- |
| Android 8.0 及以上 | `CodexRemote-X.Y.Z.apk` | 允许本次安装，打开「Codex 远程」。建议更新系统 WebView。 |
| Windows 10 / 11，64 位 | `…-Windows-x64.zip` | 完整解压，运行 `CodexRemote-Connect.exe`。 |
| Mac，Apple 芯片（M 系列） | `…-macOS-arm64.zip` | 解压后将 `CodexRemote-Connect.app` 拖到「应用程序」。 |
| Mac，Intel 处理器 | `…-macOS-x86_64.zip` | 同上。在苹果菜单 →「关于本机」查看芯片或处理器。 |

**Mac 首次打开**：应用有本地 ad hoc 签名，没有 Apple Developer ID 签名或公证。如果系统提示无法验证开发者，先尝试打开一次，核对下载来源后，进入「系统设置 → 隐私与安全性」，找到此应用，选择「仍要打开」并确认。只放行这个应用，无需关闭 Gatekeeper。若系统明确警告恶意软件或文件损坏，请停止使用并核对来源。[Apple 的说明](https://support.apple.com/zh-cn/102445)

Windows 包没有发行商代码签名，可能出现 SmartScreen 提示。请从本仓库的 Releases 下载，遇到安全软件报毒先停止安装。

### 2. 在电脑上准备 Codex

1. 参照 [Codex CLI 文档](https://developers.openai.com/codex/cli/) 安装并登录。先在电脑上打开一条普通聊天，确认能正常对话。在终端运行 `codex --version` 应能看到版本号。
2. 启动连接程序。Mac 如果询问是否允许访问本地网络，请允许。若从 Finder 启动提示找不到 CLI，确认可执行文件在 `/opt/homebrew/bin`、`/usr/local/bin`、`~/.local/bin` 或 Codex.app 的 Resources 目录，且运行所需的 Node 也在可用路径里。
3. 手机和电脑连接同一可信 Wi-Fi，或加入能互访的私人 VPN。电脑有多个地址时，在二维码上方选手机能访问的 IPv4。防火墙只向可信网络放行 TCP 47653。不要做公网端口转发。

### 3. 用手机扫码

点「扫码连接」并允许相机权限，对准电脑窗口的二维码。也可以用「复制配对码」手动配对。连接成功会显示按项目分组的聊天。允许通知后可接收完成提醒；首次连接只同步未读，不补发历史通知。

**配对码相当于遥控权限。** 连接使用 TLS，手机核对二维码中的证书指纹。任何拿到完整配对码且能访问电脑的人，都可能阅读聊天、发送指令或响应执行授权。不要上传二维码、配对码、日志原文或真实聊天截图。手机丢失或配对码泄露时，在电脑端点「撤销配对」，所有已配对手机都会断开。换电脑或地址改变时，点手机未连接横幅的「重新配对」。

## 聊天和排队

- 点击项目名称切换展开或收起。搜索匹配聊天标题或项目名。右上角方框铅笔可以选择项目，发送第一条文字时才实际创建聊天。
- 转圈表示正在执行，蓝点表示有未看的结果。返回键旁的蓝点表示其他聊天有新结果。点通知或打开对应聊天后，该聊天的蓝点消失。
- 连续操作合并为一行「正在执行 N 条命令」，点开才显示文件编辑、查看图片等细节。每轮完成后自动收起整个过程，点「用时」可回看，最终回复一直显示。
- 回复过程中按回车或点「排队」，输入框上方会出现「已排队」。Shift+回车换行。排队的消息默认在本轮结束后处理，可在开始前撤回。
- 对于连接程序正在执行的任务，点某一条的「立即发送」可把这条补充直接交给当前轮次，其余消息继续排队。输入框为空时可点「停止」。如果显示「电脑端已排队」，执行权在另一个 Codex 进程，手机可排队或撤回，需在电脑端操作立即发送或停止。
- 电脑答完后，直接在原聊天里发送。如果电脑仍占用聊天，消息会进入该聊天的 Codex 队列。看到「已排队」就不必重发，电脑端可能需要约 10 秒才开始处理。若电脑上的 Codex 已退出，请重新打开原聊天。
- 长按列表中的聊天，或点聊天右上角的「…」，可以复制深度链接（`codex://threads/会话ID`）或仅复制会话 ID。链接用于定位聊天，不含配对码。
- 点回复中的蓝色文档链接，在应用内阅读清单或报告。仅预览该聊天工作目录内的 UTF-8 文本和 Markdown 文件（.txt、.md，最大 512 KB）。点「关闭」或返回键回到原来的阅读位置。
- 未发送的文字保存在手机上，按配对电脑和聊天分开。新聊天的草稿按项目区分。关掉应用再打开相应聊天即可继续写，确认已发送或排队后清除对应草稿。清除应用数据或卸载会删除草稿。
- 在右上角「设置」调节字号（12–20，默认 14）。关闭「通知提示音」仍可收到静音通知。关掉「聊天完成通知」仍保留蓝点。系统拒绝过通知时，点「系统通知设置」重新允许。正在看的聊天完成时只响提示音，不弹通知。
- 当前范围是本机未归档的交互式 Codex 聊天，不含 Orca、子代理和云端专属会话。只发文字，历史图片用附件提示表示。

## 模型、思考深度和用量

- 点输入框下方的模型名或思考深度，选择电脑端 Codex 当前提供的模型和档位。默认跟随 Codex。手动选择按聊天保存在这台手机上，直接发送时作用于该聊天，不修改全局默认。
- 电脑启用了兼容的 Codex++「自动思考层级」扩展（1.1.1）时，支持的模型还可选择 Auto。电脑按已安装的规则为每条消息选档，再把具体档位交给 Codex。手机端需自行点选 Auto。
- 原生排队沿用当前设置。选择的档位不同时，应用会保留输入，等你确认是沿用当前设置发送，还是等任务结束后再发。电脑仍占用已完成的聊天时，也可用所选模型在新分支发送。
- 输入框下方依次为本轮输出速度（按相邻用量记录估算 tok/s）、整段会话的缓存命中率、美元费用估算、账号周额度剩余百分比。与本机 Codex++ 的计价表一致，按每次请求的模型分别计算；「部分约」表示有模型未计价。费用并非账单。额度来自电脑上「Codex 额度」的本地快照，没有周额度时取首个窗口；超过三分钟或缺少数据时显示「—」。

## 升级和常见问题

- **怎么升级？** 等手机发起的任务结束，关闭旧电脑端并换成新版。手机从 Releases 下载同一渠道的新 APK 覆盖安装，不要先卸载。正式版与 `-preview` 测试版包名不同，配对、草稿不会互相迁移。
- **手机「检查更新」看不到新版本？** 这里查的是电脑本地，不是 GitHub。将完整文件名的 APK 放在 EXE 或 .app 旁边，再点「设置 → 检查更新」。1.0.7 起正式版只接收正式 APK，测试版只接收 `-preview.apk`。Android 会检查包名、签名和版本，再由你确认安装。从更老的正式版升级请直接下载。
- **扫完码一直连不上？** 确认连接窗口显示「等待手机连接」，尝试切换二维码上方的地址。访客 Wi-Fi 可能隔离设备。检查防火墙、Mac 的本地网络权限和 VPN 路由。不要关闭整个防火墙。
- **没有聊天或提示数据库错误？** 确保连接程序和 Codex 在同一电脑用户下运行，且 `CODEX_HOME` 一致。默认使用 `~/.codex`。只使用兼容的本地记录，不能同步云端专属会话。
- **收不到完成通知？** 允许系统通知、保持常驻连接和电脑唤醒。中断网络或系统终止后台服务时，可能要等重连；本应用不使用云推送。
- **旧窗口仍有任务？** 从旧版 Windows 连接程序升级时，可以先运行 `CodexRemote-Connect.exe --handover`，旧任务结束再关闭旧窗口。仅支持临时接管协议的手机与旧版组合会使用 TCP 47654；接管期间需在旧窗口撤销配对。一般升级请等任务完成后正常重启。

## 数据和权限

手机通过局域网或私人 VPN 连接电脑，连接程序通过本机 Codex App Server 发送消息和操作队列。模型请求仍由电脑上的 Codex 按原有配置处理。手机无需填写 API 密钥。Windows 的配对凭据用当前账户的 DPAPI 保护；Mac 存在 `~/Library/Application Support/CodexRemote/pairing.bin`，仅当前用户可读写，文件本身未加密。请保护好设备账户和备份。

连接程序只读查询 `state_5.sqlite`、`thread_history_1.sqlite`、`queue_1.sqlite` 和项目映射。发送、排队、撤回、停止和响应授权通过 [App Server](https://developers.openai.com/codex/app-server/) 完成，不直接改写会话库。上游数据库和协议变化可能影响兼容性。反馈问题时请给出系统、应用版本、CLI 版本和脱敏后的报错。

## 开发和构建

每次推送到 `main` 或在 **Actions → Build → Run workflow** 手动运行，都使用 GitHub 托管环境构建 Windows x64、macOS arm64、macOS x86_64 和 Android Release。桌面包会实际启动隐藏窗口，检查 TLS 身份生成和二维码渲染；Mac 包还检查架构和本地签名。Android-signing-input 是未签名中间件，不能直接安装。

### 电脑端

在 Windows 或 Mac 上使用带 Tk 的 Python 3.13，在仓库根目录运行（推荐使用虚拟环境）：

```sh
python -m pip install -r ci/requirements.txt
python test_usage.py
python ci/package_desktop.py
```

成品在仓库上一级的 `build` 目录。Windows 也可用 `pwsh -File ./build.ps1 -HostOnly`。Mac 需要 Xcode 命令行工具，在对应架构的 Mac 上构建。

### Android

需要 PowerShell 7、JDK 17、Android SDK Platform 35 和 Build Tools 36.0.0。设置 `ANDROID_HOME`，将 JDK 的 bin 目录加入 PATH。首次构建从 Maven Central 获取 ZXing Core 3.5.3。Marked 和 DOMPurify 已包含在源码中。

```powershell
pwsh -File ./build.ps1 -AndroidOnly -Sdk $env:ANDROID_HOME
```

输出为 `../build/CodexRemote-unsigned.apk`。Windows 开发者在装好上述 Python 依赖后，可追加 `-Preview` 构建独立测试版。首次生成的 `../local-preview-key.dpapi` 由当前 Windows 账户保护，后续覆盖安装需保留它。请勿提交任何签名文件。

### 维护者发布

正式签名与公共工作流分开。审核主分支的提交和 Actions 构建结果后，在同一提交的干净工作目录，使用已登录 GitHub CLI 的维护者账户运行 `python ci/publish.py 运行编号`。运行编号是 Actions 运行页 URL 末尾的数字。脚本要求本地、GitHub 构建和受信 Mac 检出的 main 一致，核对桌面 ZIP，在 Mac 上重新编译 Android 并逐项对比 APK 内容，再用原有签名身份签名，验证版本、包名、对齐和签名后创建带四个文件的 Release。

发布端通过环境变量提供 SSH 别名 `SIGN_HOST`、Mac 工作目录 `CI_ROOT`、含 Python 和 PowerShell 的路径列表 `CI_BIN`、`JAVA_HOME`、`ANDROID_HOME` 和签名配置文件路径 `ANDROID_SIGNING_PROFILE`。签名机需能运行下方连接测试。签名配置与密钥仅保留在签名机上，绝不放入公开仓库、工作流或构建产物。其他开发者请使用自己的应用标识和签名。

### 验证

- `python test_usage.py`：用量统计、额度时效、正式版与测试版更新隔离。
- `python test_connection.py`：需要已有本地聊天。回环验证 TLS、错误配对拒绝、CLI、聊天读取、文档边界和端口接管。
- `python test_writer.py`：Windows 上用独立、未登录的临时 Codex 目录验证排队、撤回、立即发送和写入权释放。
- `python test_ui.py`：需要 Python Playwright 和 Chrome。用示例内容检查页面交互；上方两张图来自该测试。
