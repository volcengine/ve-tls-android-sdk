## 2.1.9
- 集成 C Core `v0.3.7`（固定提交 `65ae8d7911d9a8618f69b0ae464eea9db149b484`）：
  - **PutLogs Protobuf 端到端完整性加固**：在 Android 平台将热路径日志/Protobuf/压缩/WAL payload 缓冲区隔离到独立 `mmap` 私有页池，降低宿主进程共享分配器（如 Android Scudo）UAF 误写波及 SDK 请求体的风险；全链路增加增量 CRC32（ARM64 运行时硬件指令加速 + Slice-by-8 回退）、压缩后原始未压缩正文 CRC32 复核、严格 Protobuf 整包校验，以及发送/重试前的 `wire_md5` 复核；持久化模式运行中检测到批次内存损坏时自动从 WAL 原帧逐条重读重建。
  - **发送时间改写开关（默认关闭）**：新增 `LogProducerConfig.setRewriteLogTimeToSendTime(boolean)`（默认 `false` 不改写）。开启后，每次 `PutLogs` 发送前（含重试与 WAL 恢复补传）仅对外发临时副本改写 KV 日志的 `Log.Time` 及批次头时间窗口为当前发送时间，不修改 WAL 原帧和业务 KV 字段。
- **结构化错误回调与单客户端降频**：新增 `LogProducerError`、`LogProducerErrorCallback`、`LogProducerConfig.setErrorCallback`、`LogProducerConfig.setErrorCallbackThrottleIntervalMs`（默认 `3600000 ms` / 1 小时，`0` 关闭限流，单 client 按 7 元组原因键最多保留 256 键 LRU，仅初始化恢复事件豁免时间窗口）及 `LogProducerClient.getSuppressedErrorCallbackCount()`。
- JNI 与 Java 映射透传 `InvalidProtobuf`、`PayloadIntegrityFailed`、`WalRereadFailed`、`WalRecordMismatch` 为终态 `DROP_ERROR`，并消除 sender 完整性错误重复上报。

## 2.1.8
- 优化 Android DNS 解析失败后的重试。DNS 恢复后，Producer 可按现有退避策略继续发送保留在 WAL 中的日志。

## 2.1.7
- 新增异步 `LogProducerClient.open`，在 native Producer 就绪后回调，并自动恢复待发 WAL。
- 支持使用 `producerId` 绑定旧 WAL 目录。首次绑定后，同一个 App 的不同进程可在原持有者退出后仅凭 ID 接管，沿用持久化 ACK。
- 显式打开时可传入 `Application`。进入后台触发 flush，回前台唤醒保留的重试。
- 新增 `setRetryTransientHttpResponses`。可按 Producer 开启 408、499 和指定 400 响应的重试，默认关闭。

## 2.1.6
- 集成 C Core `v0.3.6`，优化 WAL 积压恢复、容量回收和旧格式续传。
- 确认旧进程退出并取得目录锁后可提前接管 WAL，缩短异常重启后的补传等待。
- 目录锁占用、等待租约和 WAL 暂时读取失败时，当前 Producer 实例可在后台退避重试。
- 局部持久化数据损坏时，继续补传后续可识别的完整记录。磁盘同步恢复后，已完整写入的日志按原记录 ID 续传。
- 保留已收到的 PutLogs 状态码和 Request ID，响应体读取失败仍可按状态处理。已签名请求关闭自动重定向。

## 2.1.5
- 集成 C Core `v0.3.5`。
- 主发布坐标保持 `io.github.volcengine-tls:tls-android-producer`，最低支持 Android 4.1（API 16）；API 16 使用主线标准坐标，不再需要单独坐标、版本后缀或 manifest 覆盖。
- API 16-20 使用系统 TLS 1.2 兼容路径；服务端需支持可协商的 `ECDHE_RSA` CBC 套件。主线发布物不引入 Conscrypt，证书和主机名校验不能关闭，也不承诺任意 HTTPS endpoint 都兼容。
- 修复 WAL 确认存在缺口时，已确认日志在重启后被重复恢复的问题。修复 WAL 记录编号复用可能导致新日志被跳过的问题。
- 持久化 client 在 native 实例存活期间独占 WAL 目录，防止仍在运行的实例被其他 client 接管。
- 接入示例兼容 API 16。

## 2.1.4
- 补全发布文档与导航，统一接入、持久化恢复、配置参考和运维指南。
- 保留模块的 Java 依赖升级至 Fastjson 1.2.84、Protobuf 3.25.8 和 at.yawk.lz4:lz4-java 1.10.1，修复已知依赖漏洞。
- 移除接入示例中未使用的 Java LZ4 依赖；Producer 主发布物不新增上述 Java 依赖。
- 保持 C Core v0.3.2、API 19 标准支持及 API 16 定制构建入口不变。

## 2.1.3
- 64 位 native 库增加 16 KB ELF 对齐，保留 API 19 主发布基线；补齐宿主打包兼容说明。
- 固定 C Core v0.3.2（1d41ec4edb850ee7dd0b7f63c49738d6a9669c21），保持最低 API 19。
- 持久化可重试失败耗尽单轮预算后自动继续发送，关闭保留 WAL；修复 ACK、队列和内存失败路径，优化 WAL/builder 开销。
- 显式单发送线程配置准确生效，保持 1 MiB/1024 条/3000 ms/64 MiB/LZ4 的默认资源配置。
- Java/JNI 区分暂时网络故障与证书、TLS 协议、URL 等永久错误，并提前校验 hashKey。
- 修复 API 19 畸形 URL 被误判为可重试 IO 的问题；低版本 Android 显式启用 TLS 1.2，保留系统证书和主机名校验。
- Persistent 认证 retain 不回调终态失败，凭证更新后只回调成功；STS 需要调用方提前刷新。

## 2.1.2
- Producer-native 主发布物最低支持 Android 4.4（API 19）。
- API 19-20 使用系统 `HttpsURLConnection`/JSSE；服务端需开放低版本系统可协商的 CBC TLS 套件，发布物不引入 Conscrypt。
- Android 请求 User-Agent 更新为 `volc-tls-android/producer/v2.1.2`。

## 2.1.1
- 发布坐标继续使用 `io.github.volcengine-tls:tls-android-producer`，不新增独立 native 坐标。
- Producer 写入路径基于 native producer，新增断点续传、退避重试、批量聚合、压缩与 Android 桥接优化。
- Android 请求 User-Agent 统一为 `volc-tls-android/producer/v2.1.1`，便于服务端识别 Android SDK 流量。
- 文档口径转向 Android Producer 写入能力；管控面、读侧和其他全量 TLS API 由 Java SDK 承接。

## 2.0.0
- 统一日志映射到 core.AdaptorUtil，producer-native 与 full 保持一致
- Producer 迁移到内部 `producer-native` 模块，公开发送 API 改为 `LogProducerClient.addLog(Log)` / `destroyLogProducer()`
- `CompressType` 公共枚举仅保留 `NONE/LZ4`，默认 `LZ4`
- 新增 TimeNs 支持与开关；支持用户自填时间与纳秒，归一化至毫秒
- 修复 demo 与脚本，提供 native/full 运行与集成测试模块
- 新增真实环境用例：资源 CRUD、搜索/直方图/分片、Kafka、下载任务、规则与机器组、分页筛选
- 统一 Android namespace；加入 Lombok 全局配置，收敛构建警告
- 最低版本提升至 Android 4.4（API 19）
- 注入统一 User-Agent：volc-tls-android/{module}/v{version}
- 新增 GitHub Actions 工作流：构建 AAR 与运行集成测试
