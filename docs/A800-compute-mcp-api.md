# M-13 算力 MCP 只读入口

本轮提供四个固定只读工具，沿用项目已使用的 MCP Java SDK 2.0.1 和无状态 Streamable HTTP。入口为 `/api/compute/mcp`，与医疗演示 `/mcp` 分开。没有申请、停止、取消、任意接口、SQL 或宿主机命令工具。需要写操作时继续使用现有受权限控制、带确认的业务 API。

## 开关、认证和 Origin

默认关闭。由服务配置显式启用：

```yaml
compute:
  mcp:
    enabled: true
    allowed-origins: http://127.0.0.1:5175,http://localhost:5175
```

启用后每个请求都要携带现有登录流程取得的 `Authorization: Bearer <token>`。无 token、无效或过期 token 返回 401；不新增 MCP 专用密钥或免鉴权入口。不要把 token 写进仓库、共享文档或截图。该接入是现有 JWT 的内部客户端接入，没有 OAuth 授权发现和第三方授权流程。

客户端若发送 `Origin`，必须精确匹配服务端配置的允许列表，否则 403；没有 Origin 的本机/服务端客户端仍须 JWT。部署时明确填写实际前端来源，不用通配符。单次请求体最大 8192 字节。

Servlet 不经过 MVC 拦截器，网关通过 `@ComputeAccess(MCP_QUERY)` 声明操作，并显式执行同一权限目录。SDK 原始 Servlet 的自动注册被禁用，仅受保护的地址有注册映射。旧医疗 `/mcp` 在默认算力隔离设置下继续 404。

## 工具白名单

| 工具 | 参数 | 角色 | 返回 |
|---|---|---|---|
| `compute_groups` | 无 | 四种角色 | 当前卡组、实际持有、预留及原因，复用算力助手的安全事实投影 |
| `compute_request_status` | `id`，1～999999999 的整数 | ADMIN / EDITOR | 申请状态、规格卡数和作业状态，排除启动配置、员工明细和幂等键 |
| `compute_workflow_status` | 同上 | 四种角色 | 流程步骤、状态和脱敏动作状态，不返回原始回执、通知对象或租约令牌 |
| `compute_knowledge` | 可选 `q`、`category`，均为不超过 200 字符的文字 | 四种角色 | M-14 文档、出处、文档与适用版本；分类同知识接口 |

编号范围与现有助手的确定性编号解析一致，超过范围明确拒绝，不能截断后查询其他编号。参数 schema 设置 `additionalProperties=false`，业务入口再次检查字段、类型和整数边界。所有工具声明 `readOnlyHint=true`；返回业务内容的 `authorizesExecution=false`。工具列表公开固定目录，调用仍逐项按角色校验。VIEWER / REVIEWER 调用申请工具返回 `isError=true`，没有申请字段。

调用身份在已认证 HTTP 请求内提取，作为不可变上下文传给 SDK；工具处理线程按该身份执行原有服务，并在结束时恢复线程原安全上下文。工具参数不能覆盖 actor、角色或后端地址。工具不向模型发送自由问题。

## 协议示例

先 `initialize`，读取返回的 `protocolVersion` 后放入后续 `MCP-Protocol-Version` 头。`Accept` 应同时包含 `application/json, text/event-stream`，`Content-Type` 为 `application/json`。

```json
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"compute-client","version":"1"}}}
```

```json
{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
```

```json
{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"compute_knowledge","arguments":{"q":"R-15 规则说明","category":"RULE"}}}
```

SDK 处理初始化、通知、工具目录、协议版本和 JSON-RPC 错误；工具业务错误以 `isError=true` 返回。成功结果在 `content[].text` 中保存 JSON。无状态服务不分配会话 ID，不提供服务端主动 SSE 通知；GET/DELETE 由 SDK 返回不支持。

协议依据：[MCP Streamable HTTP 规范](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)。

## 审计与错误

复用平台库 `bm_compute_operation_audit`，无需迁移。已认证的传输请求记录 `MCP_TRANSPORT`，包括被拒的 Origin 和未知工具所在的传输请求；进入白名单处理器后记录 `MCP_TOOL_ATTEMPT` 和 `MCP_TOOL_RESULT`，附调用人、角色、工具名、结果和适配版本。协议层拒绝的未知工具和 schema 错误不会进入业务处理器。

审计只保留元数据，不保存 token、原始参数、问题全文、工具结果、启动配置或回执原文。网关审计不可用时返回 503；工具结果审计失败时返回错误并丢弃业务查询结果。业务工具全部只读，因此审计失败不会留下申请或执行动作。匿名请求由原认证链路返回 401，未进入算力 MCP 审计。

## 验收范围

`ComputeMcpHttpTest` 在本机随机测试库验证真实 HTTP 初始化、工具列表、四种角色、身份隔离、字段脱敏、非法参数、未知/写/医疗工具拒绝、Origin、无额外 Servlet 映射和审计失败阻断。部署默认保持关闭；本轮没有在共享库开启 MCP，也没有加入写工具或实机执行能力。
