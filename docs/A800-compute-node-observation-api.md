# N-16 节点观测上报接口

`POST /api/compute/node-observations` 在 `compute` profile 下接收单条观测。业务库 V19 扩展现有 `resource_observation`，使用唯一索引处理重试，并记录上报时的来源类型。模拟观测和既有历史记录继续使用原路径。REAL 启动限制继续生效。

## 权限与来源

使用 `ADMIN` 的 Bearer Token。匿名返回 HTTP 401，已登录但权限不足返回 HTTP 403。接收成功返回 HTTP 200、`code=0`，校验拒绝返回 HTTP 200、`code=500` 和明确原因码。数据接收成功表示该条记录已保存，后续快照独立判定调度可用性。

先在 `/api/compute/data-assets/{code}` 配置对应资产的 `authoritativeSource`、`sourceKind` 及可选的 `maxAgeSeconds`，再发布并同步规则集合。草稿配置在激活前不生效。来源名称精确匹配，`A800_DEMO_FIXTURE` 和 `A800_SIMULATOR_V1` 是内置来源，由样例或模拟器写入。

| `eventType` | 发布资产 | `resourceId` | 成功时的 `value` |
|---|---|---|---|
| `GPU` | `GPU_OBSERVATION` | 已登记的 GPU UUID。必填 `localIndex`，须与节点和 UUID 的登记一致 | `healthy`、`occupied` 为布尔值。可选 `utilizationPercent` 为 0～100 的整数，`vramUsedBytes` 为 0～登记显存容量的整数字节 |
| `NODE_WATERMARK` | `NODE_WATERMARK` | 节点的 `nodeKey` | `memoryUsedBytes`、`temporaryUsedBytes`、`persistentUsedBytes` 为整数字节，分别在 0 和登记物理容量之间 |
| `CONTAINER` | `RESOURCE_USAGE_LOG` | 同节点内的外部容器稳定 ID，最多 255 字符 | `running` 为布尔值。保留容器 ID 和现场状态，作业与部署关联字段留空 |
| `HEARTBEAT` | `NODE_WATERMARK` | 节点的 `nodeKey` | `alive` 为布尔值 |

每条上报必填 `subjectId`、`resourceId`、`eventType`、`timestamp`、`value`、`source`。`subjectId` 是 `compute_node.id` 的正整数。`timestamp` 使用带 `Z` 或偏移的 ISO-8601 采集时间，服务端转换为 UTC 并截断到微秒。无时区、早于 MySQL 可存范围或晚于服务端接收时间的观测会拒绝。节点水位的三个值使用同一轮采集，临时盘和持久盘应与节点登记的容量及挂载范围对应。

- `testOnly` 默认为 `false`，要求资产来源类型为 `CONNECTED`。显式传 `true` 时要求来源类型为 `SIMULATED`。测试配置使用隔离库和单独的来源名称。
- `status` 默认为 `OK`。失败时传 `status: "ERROR"`、`value: null` 和 `errorCode`。原因码由大写英文字母开头，可包含大写字母、数字和下划线，最多 64 字符，例如 `DCGM_TIMEOUT`。成功必须提交完整的必需值。
- 服务端按采集时间加上已发布的 R-11 和资产最大年龄两者较小值计算 `validUntil`。历史观测可以入库，入库时间不会刷新有效期。
- 同节点、来源、事件类型、资源 ID 和 UTC 微秒采集时间组成重试标识。内容相同返回原 `observationId`；同标识内容不同返回 `OBSERVATION_CONFLICT`。重试应保留原采集时间与原值。
- 快照按采集时间取最新的 GPU 和节点水位，最近一条失败时保留失败，不回退到更早的成功记录。过期、来源不符或入库时的来源类型与当前发布不符均不能作为可用调度证据。容器与心跳当前仅保存供核查。
- 解析为 JSON 对象后发生的业务拒收记录来源和原因，进入现有算力操作审计。原始值、容器命令、挂载详情和账号日志不进入拒收审计。通过上报接口也不会改写申请、分配或持有账本。

## PowerShell 示例

以下示例用于隔离测试。以样例节点 ID `1`、`a800-demo` 和本地卡号 0 的 `GPU-DEMO-0` 为例。先把上表的三项资产以 `SIMULATED` 和来源 `N16_ISOLATED_COLLECTOR` 发布到隔离环境。

```powershell
$baseUrl = 'http://127.0.0.1:18080'
$login = Invoke-RestMethod -Method Post -Uri "$baseUrl/api/auth/login" -ContentType 'application/json' -Body (
  @{ username = 'admin'; password = '<隔离环境管理员密码>' } | ConvertTo-Json
)
if ($login.code -ne 0) { throw $login.msg }
$headers = @{ Authorization = "Bearer $($login.data.token)" }
$url = "$baseUrl/api/compute/node-observations"

$timestamp = [DateTimeOffset]::UtcNow.ToString('o')
$common = @{ subjectId = 1; timestamp = $timestamp; source = 'N16_ISOLATED_COLLECTOR'; testOnly = $true }
$gpu = $common + @{ eventType = 'GPU'; resourceId = 'GPU-DEMO-0'; localIndex = 0;
  value = @{ healthy = $true; occupied = $true; utilizationPercent = 16 } }
$watermark = $common + @{ eventType = 'NODE_WATERMARK'; resourceId = 'a800-demo';
  value = @{ memoryUsedBytes = 1073741824; temporaryUsedBytes = 536870912; persistentUsedBytes = 1073741824 } }
$container = $common + @{ eventType = 'CONTAINER'; resourceId = 'test-container-17'; value = @{ running = $true } }
$heartbeat = $common + @{ eventType = 'HEARTBEAT'; resourceId = 'a800-demo'; value = @{ alive = $true } }

foreach ($report in @($gpu, $watermark, $container, $heartbeat, $gpu)) {
  $result = Invoke-RestMethod -Method Post -Uri $url -Headers $headers -ContentType 'application/json' -Body (
    $report | ConvertTo-Json -Depth 5
  )
  if ($result.code -ne 0) { throw $result.msg }
  $result.data
}

$failedGpu = $gpu.Clone()
$failedGpu.timestamp = [DateTimeOffset]::UtcNow.ToString('o')
$failedGpu.status = 'ERROR'
$failedGpu.errorCode = 'DCGM_TIMEOUT'
$failedGpu.value = $null
Invoke-RestMethod -Method Post -Uri $url -Headers $headers -ContentType 'application/json' -Body (
  $failedGpu | ConvertTo-Json -Depth 5
)
```

重发 `$gpu` 会得到相同的观测编号。对该节点调用 [证据快照接口](A800-compute-evidence-api.md) 可查到 GPU 和节点水位的原始采集时间、失效时间及不可用原因。要验证全量快照可用，需要为节点登记的每张卡提交有效观测。

典型的拒收原因包括 `MISSING_FIELD`、`UNKNOWN_NODE`、`UNKNOWN_GPU`、`GPU_NODE_MISMATCH`、`GPU_INDEX_MISMATCH`、`NODE_RESOURCE_MISMATCH`、`SOURCE_MISMATCH`、`SOURCE_KIND_MISMATCH`、`VALUE_OUT_OF_RANGE` 和 `OBSERVATION_CONFLICT`。

## 节点采集器对接

Linux 节点端脚本、配置、运行和排查方法见 [A800 节点只读采集器](A800-compute-node-collector.md)。

1. 运维提供节点的 `subjectId`、`nodeKey`、GPU UUID 与节点内卡号清单，以及临时盘和持久盘的挂载范围。将 GPU、水位和容器各自的采集来源登记并发布，连接真实采集器时使用 `CONNECTED`。
2. 节点端从 GPU 采集器获取健康、占用和可选利用率，从操作系统或 node_exporter 获取内存和对应挂载点的已用字节，并用容器运行时获取容器稳定 ID 与状态。每轮记录真实采集时间，节点时钟与服务端同步。任何必需指标采集失败时按资源上报 `ERROR`。
3. 使用配置的采集频率上报，确保正常间隔和网络抖动落在发布的时效阈值内。网络超时或服务端暂时不可用时重发原报文，结构、权限和来源错误先修正配置。采集器凭据独立保管，当前接口复用平台管理员鉴权。
4. 先在隔离环境用快照确认新来源、采集时间、失败与过期行为。真实动作执行、容器归属对齐、通知继续由 N-17～N-19 接入。

## 验证结果与复现

隔离 MySQL 8 中，56 项既有回归和 2 项新增 HTTP 用例全部通过。新增用例覆盖鉴权、四类上报、六项必填信息、节点与 GPU 错配、来源和数值验证、失败入库、并发重试、乱序及过期证据。模拟器、证据快照和 REAL 启动限制均通过回归。

将 `COMPUTE_ONTOLOGY_MYSQL_URL`、`COMPUTE_MYSQL_USERNAME` 和 `COMPUTE_MYSQL_PASSWORD` 配置为有临时库创建权限的独立 MySQL 8 实例。测试创建并清理名称带随机后缀的隔离数据库。

```powershell
$env:COMPUTE_MYSQL_SMOKE = 'true'
mvn -f bemodel-server/pom.xml '-Dtest=ComputeNodeObservationHttpTest,ComputeEvidenceDatabaseTest,ComputeEvidenceEvaluationDatabaseTest,ComputeSimulatorDatabaseTest,ComputeSimulatorHttpTest,ComputeRuntimeSettingsTest' test
```
