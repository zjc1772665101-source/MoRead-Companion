# ACP Bridge

轻量、零第三方依赖的 Node.js 20+ ACP 网关。手机「墨汁 · 共读」通过 HTTPS/WSS 连接反向代理，Bridge 为每条 WebSocket 启动一个配置中允许的完整 ACP Agent 进程，在 WebSocket 文本帧和该进程的 stdio NDJSON JSON-RPC 2.0 之间透传。实际支持的 ACP 方法和能力取决于 Agent。

本服务设计用于俄勒冈单实例、单 Pro 账号的个人使用；不提供多账号轮询或账号池，也不提供 OpenAI/Anthropic 兼容的裸模型 API 代理。请遵守 Agent 服务及账户的适用条款。

## 本地启动

复制 `config.example.json` 为 `config.json`，设定高强度随机 `authTokens`、各 Agent 的绝对路径 `cwd`、命令和参数，确保工作目录存在且运行用户有权限。示例使用 Linux 路径；Windows 请改成如 `C:\\workspace` 的绝对路径。无需安装依赖：

```sh
cd acp-bridge
node src/server.mjs --config ./config.json
npm test
```

也可使用 `ACP_BRIDGE_CONFIG` 指定文件，以 `ACP_BRIDGE_HOST`、`ACP_BRIDGE_PORT`、`ACP_BRIDGE_TOKEN` 覆盖配置。多个 token 用逗号分隔。配置文件仍然必需。`GET /healthz` 不需鉴权；`GET /v1/agents` 和 `WSS /v1/acp?agent=agy` 必须发送 `Authorization: Bearer <token>` 请求头。URL 中的 token 不被接受。连接期间每个客户端独占一个 Agent 进程。

`agy` 使用 `agy acp`；CodeBuddy 使用 `codebuddy --acp`，WorkBuddy 以实际安装的 CLI 和 ACP 支持为准。其他 Agent 填写其 stdio ACP 命令、参数及工作目录。命令不经过 shell；确保其可由服务运行用户的 PATH 找到。可选 `env` 为子进程添加环境变量。`mcpServers` 是管理员预先配置的静态 ACP MCP 列表；客户端不能提交非空 MCP 列表。`session/new`、`session/load` 和 `session/resume` 的 `cwd` 只能为配置的工作目录，未提供时自动填入。客户端可以显式传空 MCP 列表以不使用默认值。

上述三个会话方法中，`cwd` 缺省、为 `null` 或空字符串时使用配置的目录；非空路径必须与其规范化后相同（允许末尾斜杠）。`mcpServers` 缺省或为 `null` 时使用管理员配置的静态列表，未配置时使用 `[]`；显式 `[]` 保持为空，其他值被拒绝。Bridge 不接受 JSON-RPC 批处理数组。

资源限制可在配置中调整：`maxFrameBytes` 默认 4 MiB，`maxConnections` 默认 16，单条消息 `maxFragments` 默认 256，未完成分片 `fragmentTimeoutMs` 默认 30000 毫秒；`maxQueuedBytes` 默认 8 MiB，分别限制发送到客户端和 Agent 的写队列。所有限制必须是正整数，超限连接将被关闭；分片超时也会关闭连接。

`heartbeatIntervalMs` 默认 30000 毫秒。Bridge 按此间隔发送 WebSocket Ping，连续两个心跳周期未收到任何合法客户端帧时以 `1001` 关闭连接。`idleTimeoutMs` 默认 1800000 毫秒（30 分钟）。双向均无文本、二进制或续帧达到该时长后，Bridge 以 `1000` 和 `Idle timeout` 关闭连接。Ping 和 Pong 不会重置空闲计时。两项均接受 `0`（禁用对应计时器）或 `100` 至 `2147483647` 的整数毫秒值。关闭连接会回收对应的 Agent 进程。

弱网续流保活：`detachGraceMs` 默认 90000 毫秒（允许 `0` 禁用或 `1000`–`600000`），`maxReplayEvents` 默认 512（`1`–`4096`），`maxReplayBytes` 默认 1048576 字节（`4096`–`16777216`）。仅当客户端握手携带 `X-MoRead-Resume-Mode: 1` 且未进入私密查书/书库租约作用域时，非正常断线（如网络闪断或心跳超时 `1001`）才在保活窗口内暂留进程并缓存有界事件；保活中进程仍计入 `maxConnections` 预算，客户端主动 `Close(1000)`、缓存溢出或窗口超时均立即回收。重连携带 `X-MoRead-Resume-Token` 和 `X-MoRead-Last-Seq` 可滚动轮换令牌并补发遗漏帧；失效或溢出返回 HTTP `410`。

## 部署资产与俄勒冈 VPS

`deploy/` 包含安装脚本、systemd 加固单元、Cloudflare Tunnel / nginx / Caddy 示例、自由聊天规则、权限安全参考和零额度冒烟工具。示例域名均须自行替换。俄勒冈现有 443 由其他服务占用：复用现有 cloudflared 隧道直接连接 Bridge 的 loopback 端口，或接入现有 nginx 再连接 Bridge；不要为此启动占用 443 的 Caddy。模板仅供人工合并，安装器绝不修改现有代理或隧道配置。独立 VPS 的 Caddy 示例要求该机器有可用的 80/443。

在目标机器本地准备 Node 20+ 和 Agent 后，从本目录运行（脚本不会自动启动服务）：

```sh
bash deploy/install-bridge.sh --dry-run --agy-bin /path/to/agy
sudo bash deploy/install-bridge.sh --agy-bin /path/to/agy
```

可用 `--user ubuntu` 选择已有用户（推荐专用低权限用户）、`--prefix /srv/acp`、`--port 18787`、`--codebuddy-bin /path/to/codebuddy`、`--token-file /absolute/path` 调整。显式路径须为绝对可执行文件路径，路径和用户名不得包含空格。默认创建 `/srv/acp/bridge`、独立的 `agy-data` 与各 Agent 工作目录，目录权限 0750，令牌和配置为 0600；重复运行保留令牌、已有配置和自定义 AGENTS.md。更改端口或 Agent 后须手动核对并更新已有配置和代理。没有安装 codebuddy 时自动跳过，其配置示例保留在 `config.example.json`；WorkBuddy 需确认实际提供 `codebuddy --acp` 的 CLI 路径。

以**相同服务用户**完成单 Pro 账号登录，使用独立目录避免污染已有 T3/CLI 登录状态。下面按默认专用用户和路径示例，实际路径请替换：

```sh
sudo -H -u acp /path/to/agy acp --app-data-dir /srv/acp/agy-data --login
sudo systemctl daemon-reload
sudo systemctl enable --now acp-bridge
```

服务运行参数包含 `agy acp --app-data-dir /srv/acp/agy-data --sandbox`。按 `deploy/cloudflared-ingress.example.yml` 将子域名规则放在现有 catch-all 之前；或将 `deploy/nginx-acp-bridge.conf.example` 合并到现有 nginx server，再由现有 Tunnel 指向该 server。代理端口须与实际配置一致。人工检查并应用现有隧道或 nginx 的配置变更。客户端使用 HTTPS/WSS，并在请求头提供 Bearer token。

`deploy/agy-workspace/AGENTS.md` 是中文为主的自然伴读规则，首次安装时复制到 AGY 工作区，已有文件不覆盖。`deploy/agy-settings.example.json` 是安全参考说明，**不是经过验证的 agy 原生设置文件**：保持 `--sandbox`，不要使用 `--dangerously-skip-permissions`，并在手机端逐次审查独立权限确认。客户端和 Agent 是否实际支持相应权限弹窗需要实机验证；工作目录约束也不能替代沙箱。阅读上下文和 MCP 应由用户授权后再配置。

零额度验收不会发送 `session/prompt`。为避免 token 进入命令行历史，用环境变量读取令牌：

```sh
ACP_BRIDGE_TOKEN="$(sudo cat /srv/acp/bridge/token)" node deploy/smoke-test.mjs --url http://127.0.0.1:8787 --agent agy
```

也可用 `--url https://acp.example.com` 从外部测试；`--token` 参数可用，但可能被 shell 历史或进程列表记录。结果为 `auth_required` 表示链路可用但 Agent 需要登录，默认退出码为 0；需要必须完成登录时加 `--require-session`。通过 `sudo bash deploy/install-bridge.sh --rotate-token` 轮换令牌（自定义路径和用户须传入相同参数），再执行 `sudo systemctl restart acp-bridge` 并更新客户端令牌。停止并禁用服务的回滚命令是 `sudo systemctl disable --now acp-bridge`，数据和文件保留；代理变更需按原有配置手动回滚。

冒烟结果 `ok` 和 `auth_required` 都包含布尔字段 `bookLookupV1`。WebSocket 101 响应携带 `X-MoRead-Book-Lookup: 1` 时，该字段为 `true`，表示 Bridge 声明支持查书协议 v1。响应头缺失或值不同时为 `false`。

## 安全注意事项

Bridge 本身不提供 TLS；公网仅暴露经过正确配置的 HTTPS/WSS 反向代理。不要提交实际配置或密钥，定期轮换 token。限制配置、Agent 凭据和工作目录的系统权限；Agent 和预配置 MCP 可以执行其账户有权执行的操作，cwd 校验并非进程沙箱。使用专用低权限账户、系统隔离及网络防火墙降低风险。设置适当的连接和帧大小上限，审查 Agent 的权限请求。日志会脱敏 Bearer 和配置的 token，并限制 stderr 输出长度，但不要依赖日志脱敏保护所有可能的秘密。
