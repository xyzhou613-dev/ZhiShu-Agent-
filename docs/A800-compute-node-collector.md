# N-16 A800 节点只读采集器

采集器在 A800 Linux 宿主机上运行，使用 Python 3.10+ 标准库、NVIDIA 驱动提供的 `nvidia-smi` 和本机 Docker CLI。采集器读取命令输出、Linux `/proc` 和已配置的文件系统，再调用现有节点观测接口。运行账号需要能读取宿主机 GPU 状态和本机 Docker Socket。接口、观测值和调度可用性的定义见 [节点观测 API](A800-compute-node-observation-api.md)。

## 配置

复制 [配置示例](../tools/node_observation_collector.example.json)，替换示例节点、GPU、挂载、来源和地址。

| 配置项 | 填写方式 |
|---|---|
| `apiUrl` | `POST /api/compute/node-observations` 的完整 URL。远端使用 HTTPS，本机假服务可用环回 HTTP。采集器直连该地址，不跟随重定向。 |
| `nodeId`、`nodeKey` | 平台 `compute_node.id` 和 `node_key`。 |
| `gpus` | 按平台注册的完整物理 GPU 清单填写 UUID 和 `localIndex`。以 UUID 识别设备，以节点内卡号交叉校验。采集器会为清单内未找到或身份不一致的卡上报失败。 |
| `mounts.temporary`、`mounts.persistent` | 分别填写绝对挂载点 `path` 和 Linux `/proc/self/mountinfo` 中的挂载来源 `source`。使用实际挂载点本身。设备别名须以节点挂载记录为准。 |
| `sources` | 分别填写 `GPU_OBSERVATION`、`NODE_WATERMARK`、`RESOURCE_USAGE_LOG` 已发布的权威来源编码。心跳复用 `NODE_WATERMARK`。真实采集器对应三个资产的来源类型应登记为 `CONNECTED`，并发布、同步生效。 |
| `intervalSeconds`、`evidenceMaxAgeSeconds` | `evidenceMaxAgeSeconds` 填已发布的 GPU 和节点水位有效期中较小的值。每种资产的有效期以 R-11 和该资产最大年龄两者较小值为准。采集间隔必须短于它，并留出采集与传输耗时。该字段只校验本地间隔，证据有效期仍由后端计算。 |
| `commandTimeoutSeconds`、`requestTimeoutSeconds`、`maxAttempts` | 单条命令超时、每次 HTTP 超时及每条观测最多尝试次数，默认分别为 8 秒、4 秒和 3 次。 |
| `testOnly` | 真实来源保持 `false`。隔离测试需要在后端发布 `SIMULATED` 来源时可显式设为 `true`。 |

Bearer Token 只从环境变量 `COMPUTE_NODE_OBSERVATION_TOKEN` 读取，使用平台管理员登录取得的 Token。通过运行环境或密钥管理注入，配置和日志均不包含凭据。节点与后端应同步时钟。已发布的时效阈值或采集配置变化后，需要同步更新配置并重启采集进程。

## 运行

完成现场部署确认后，在节点上的仓库目录执行：

```bash
cp tools/node_observation_collector.example.json ./node-observation.json
# 编辑 node-observation.json，并在当前进程环境注入 COMPUTE_NODE_OBSERVATION_TOKEN。
python3 tools/collect_node_observations.py --config ./node-observation.json
```

定时模式持续运行，首轮立即采集。每轮结束后按配置安排下一轮，超出间隔时记录日志并等一个间隔后再采集。

```bash
python3 tools/collect_node_observations.py --config ./node-observation.json --watch
```

单轮退出码 `0` 表示采集和全部上报完成，`1` 表示存在采集或上报失败，`2` 表示配置、凭据或运行环境错误。定时模式在单轮失败后继续，Ctrl+C 可停止。

## 采集与排查

| 类型 | 判定和失败处理 |
|---|---|
| GPU | UUID、卡号和显存等从 NVIDIA 查询取得，按 UUID 合并行重映射、ECC 和进程观测。健康要求 ECC 已启用、易失期不可纠正错误数为零、无待处理或失败的行重映射，也无已知待执行恢复动作。发现进程、未识别的 GPU 使用者或正的显存用量即判占用。利用率是可选指标，0% 不代表空闲。不可读取的必需指标上报 `ERROR`。MIG 开启或无法确认模式时按失败上报。驱动自身使用显存时也可能保守判为占用。 |
| 节点水位 | 内存为 `(MemTotal - MemAvailable) × 1024` 字节。磁盘根据打开的目录文件描述符取得挂载 ID，核对实际挂载点和来源，再用 `statvfs` 计算已用字节。任一项失败时，上报整条水位观测失败。 |
| 容器 | 仅从本机 Docker 列表读取 64 位十六进制完整 ID 和状态。状态为 `running` 时上报 `running=true`。已知状态如 `paused` 或 `exited` 上报 `false`。无法识别的状态上报失败。Docker 列表失败时，为该进程上一轮已知的容器上报失败。首次列表失败时记录类别错误，没有稳定 ID 就不构造观测。 |
| 心跳 | 使用本轮开始的 UTC 时间，独立上报 `alive=true`。各资源带自己的采集时间和结果。 |

已知资源读失败时，报文包含 `status=ERROR`、`value=null` 和 `errorCode`。网络超时、连接异常或临时 HTTP 错误会按有限次数重发同一份报文。重试期间保持原采集时间和值。某条上报失败后，其他已采集观测继续发送。

| 日志 | 排查方向 |
|---|---|
| `COLLECTION_FAILED` | 看 `event`、`resource` 和 `reason`。如 `GPU_IDENTITY_MISMATCH` 核对 UUID 和卡号。 `GPU_HEALTH_UNAVAILABLE` 或 `GPU_OCCUPANCY_UNAVAILABLE` 核对驱动输出和采集权限。 `TEMPORARY_MOUNT_MISMATCH` 或 `PERSISTENT_MOUNT_MISMATCH` 核对实际挂载及其来源。 |
| `UPLOAD_RETRY` | 检查网络或后端临时故障。`attempt` 表示本次失败后将重发原报文。 |
| `UPLOAD_FAILED` | `HTTP_401` 或 `HTTP_403` 核对 Token 是否有效及角色是否为 ADMIN。 `SOURCE_MISMATCH`、`SOURCE_KIND_MISMATCH` 核对激活的来源登记。字段与数值拒收按结构化原因码和报文的资源标识排查。 |
| `ROUND_FINISHED`、`ROUND_OVERRUN` | 比较本轮报文数和接收数。持续超时需核对采集耗时、连接时延和已发布的时效配置。 |

GPU 查询和进程可见性的依据见 [NVIDIA SMI 文档](https://docs.nvidia.com/deploy/nvidia-smi/index.html) 和 [NVIDIA 行重映射说明](https://docs.nvidia.com/deploy/a100-gpu-mem-error-mgmt/latest/user-visible-statistics.html)。挂载 ID 的定义见 [Linux `/proc` 文档](https://www.kernel.org/doc/html/latest/filesystems/proc.html)。Docker 完整 ID 和状态来源见 [Docker 容器列表文档](https://docs.docker.com/reference/cli/docker/container/ls/)。

## 验证

从仓库根目录执行。本次共 19 项测试通过，其中采集器新增 15 项，既有容器身份采集器 4 项。验收使用命令输出样例和绑定到环回地址的假 HTTP 服务。

```bash
python3 -m unittest discover -s tools/tests -v
```

已验证四类报文及 UTC 时间、0% GPU 利用率下识别占用、GPU 身份错配、挂载缺失或来源不符时拒绝水位、必需数据失败上报、单轮与定时控制、权限和业务拒收，以及有限重试。假服务模拟首次已接收但响应超时，第二次收到字节相同的请求并返回原观测编号，保留一条模拟记录。

现场仍需核对真实驱动输出和进程可见性、GPU 空闲时的显存基线、节点时钟、Docker 权限和挂载来源。经现场安排后，需要再用实际 BeModel 接口验收入库及重发幂等，核对证据快照的来源、采集时间、有效期和过期拦截。
