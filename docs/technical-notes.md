# 视频上传与文字解析技术记录

更新日期：2026-12-08。产品要求以 requirements-v0.1.md 为准；以下区分当前代码、暂用参数和实际验证，不将短视频完整链路或独立工具检查推断为全部视频解析验收通过。

## 当前选择与边界

- Java 17、Spring Boot 3.5.16、Maven 3.9.16 与 Wrapper 3.3.4 保留 T01 基线。
- MyBatis-Plus 3.5.18 + Flyway + MySQL 保存上传会话、视频资产和解析任务检查点；Redis 保存临时上传分片进度；MinIO SDK 9.0.4 保存原视频和持久识别输入。
- MinIO SDK 的 Maven 依赖需要显式 okhttp-jvm 5.5.1，并将 Kotlin 版本对齐 SDK 所需的 2.1.21。编译、HTTP 替身及本机真实 MinIO 读写均已通过；本机服务端为用户启动的 RELEASE.2025-07-23T15-54-02Z。
- 同源静态页面，无前端框架或独立打包。浏览器以文件切片逐段读取，不将整段视频加载到一个 ArrayBuffer。
- 页面及文档的项目显示名为 VideoSight；已有包名、构建产物、数据库、存储桶和浏览器存储键保留现有技术标识，继续复用已保存资产和续传定位。
- 默认 `app.upload.enabled=false`、`app.parse.enabled=false`。上传启用后才创建数据源、Flyway、Redis 和对象存储组件；两个开关均启用后才派发解析消息并连接消费者。基础页面启动不要求提供密钥，连接信息仅在被忽略的 `config/application-dev.yaml`。
- 单后端实例、本地单人使用；本轮增加 RocketMQ Java 客户端 5.3.4。上传仍以固定条带锁协调同会话关键操作；解析以数据库短事务领取阶段，不引入 Redisson、用户表或内容秒传，不承诺跨实例协调。

## Spring Task 定时任务线程池

Spring Task 使用一个 `videosight-scheduler-*` 线程触发定时方法。定时方法通过 CAS 获取提交资格，然后调用 `execute()`。四个任务的业务操作由同一个工作线程池执行。

| 任务 | 调度配置（默认值） | 实际业务执行线程 |
| --- | --- | --- |
| MinIO 上传过期及已完成会话补偿清理 | `app.upload.cleanup-delay-ms` 为 600000 ms | `videosight-task-*` |
| 解析消息派发 | `app.parse.dispatch-delay-ms` 为 2000 ms | `videosight-task-*` |
| 解析恢复扫描 | `app.parse.recovery-delay-ms` 为 15000 ms | `videosight-task-*` |
| MQ 消费者连接检查 | `app.parse.mq-check-delay-ms` 为 15000 ms，`app.parse.mq-initial-delay-ms` 为 3000 ms | `videosight-task-*` |

- Spring Boot 通过 `spring.task.scheduling.pool.size=1` 配置 `taskScheduler`。`ScheduledTaskConfiguration` 在上传开启时创建 `scheduledBusinessExecutor`，核心和最大线程数均为 4，keepAlive 为 0 ms，队列为 `ArrayBlockingQueue<>(4)`，拒绝策略为 `AbortPolicy`，线程名为 `videosight-task-N`。队列元素是待执行的定时任务。专用池通过 `@Bean(defaultCandidate = false)` 和 `@Qualifier` 与 MVC 使用的 `applicationTaskExecutor` 隔离。
- 上传开启即注册 `ScheduledTasks.cleanup`。解析和上传同时开启时，`ParseScheduledTasks` 注册三个解析定时入口（包括 MQ 连接检查的首次延迟）。四种入口共用 `ScheduledTasks` 的提交和关闭流程。已有 MQ 对象锁由工作线程获取。
- 每类任务有独立的 `AtomicBoolean`，CAS 成功后占用标记，覆盖提交、排队和运行。后续触发遇到已占用的同类任务便跳过。工作线程在 `finally` 中释放标记，提交失败也会释放。拒绝提交记录任务类型，后续触发可以重试。未预期的运行异常仅记录任务类型和异常类。
- 四类任务的 `fixedDelay` 均从定时方法返回时计时。以清理默认 10 分钟为例，清理若耗时 12 分钟，第 10 分钟的触发会被 CAS 跳过，约第 20 分钟的触发可提交下一轮，无需从清理完成再等满 10 分钟。
- 每个 JVM 最多同时存在四个已提交的定时任务，清理阻塞占用一个工作线程，其余三个任务仍可提交和运行。派发与 MQ 连接检查可能在业务线程内等待同一把 MQ 对象锁。
- 关闭时，`ScheduledTasks` 的 `@PreDestroy` 停止接单并调用 `shutdown()`，最多等待 10 秒处理已接收任务。超时或关闭线程被中断时，`shutdownNow()` 请求中断工作线程，并释放退回的排队任务的标记。关闭线程原有的中断状态会恢复。外部 IO 能否及时结束取决于其超时及中断处理。

CAS 去重的范围是同一 JVM 中同类型的定时任务。跨轮次重试依靠现有的 MySQL 持久状态、上传补偿清理及解析恢复扫描。验证记录见 [开发任务与验证记录](tasks.md#定时调度与业务执行隔离2026-12-08)。

## MyBatis-Plus 持久层

上传与解析继续通过既有 Repository 入口。MyBatis-Plus 的 Spring Boot 3 starter 服务于 Java 17 和 Spring Boot 3.5.16，Mapper、Flyway 和 Spring 事务管理器共用上传开关控制的数据源。关闭解析仍可读取已保存的资产和任务。Spring JDBC 和 MySQL JDBC 驱动仍在底层工作，生产仓储通过 Mapper 执行 SQL。[MyBatis-Plus 安装说明](https://baomidou.com/getting-started/install/#spring-boot3) [MyBatis-Spring 事务](https://mybatis.org/spring/transactions.html)

- 上传方面，`video_asset` 按主键和 `upload_id` 的单表操作使用 `BaseMapper`，保留 MySQL 自增主键，由框架回填到可写的行模型，再转换为不可变的 `VideoAsset`。`upload_session` 的行锁、状态推进、查询排序和清理标记使用显式 SQL，资产插入和完成标记仍在同一短事务中。
- 解析方面，领取、派发回执、续租、恢复和回写使用 Mapper XML 的显式 SQL。`task_id + kind + unit_index` 仍唯一标识处理单元，代数匹配保护当前派发与执行，回写额外核对 `lease_token`。更新行数、`FOR UPDATE`、唯一键冲突重试、明确清空可空字段以及 ASR 不确定计费门槛均保留。
- `Instant` 类型处理器以 UTC 读写原有 `DATETIME(3)` 字段。MyBatis 会话缓存限制在单条语句，让仓储在一次事务中的重复查询照常执行。既有 Flyway V1–V3 的脚本、表、主键和数据沿用。

迁移里的一次回归可以用于面试。查询 `parse_unit` 待派发列表时，每行对应一个处理单元。最初直接把一行映射成 `PendingDispatch(WorkMessage, attempts)`，将任务 ID、类型、序号、代数放在嵌套映射里。MyBatis 处理嵌套结果时会按外层结果映射计算行标识并复用已有对象，这个外层只有 `dispatch_attempts` 可用于区分结果。同一任务的 ASR 与 OCR 行尝试次数都为 0 时，仓储测试实际只收到了 ASR，工作流中的 OCR 调用次数为 0，任务继续处于 RUNNING。最终映射以处理单元身份和代数为字段，一行映射为一个 `DispatchRow`，再由仓储构建消息。用同一任务同时派发 ASR/OCR 的回归检查确认两个单元均执行并保存结果。[MyBatis 嵌套结果映射实现](https://mybatis.org/mybatis-3/ja/jacoco/org.apache.ibatis.executor.resultset/DefaultResultSetHandler.java.html)

## 标识与数据位置

| 标识或内容 | 位置与职责 |
| --- | --- |
| requestKey | 浏览器在初始化请求前持久保存；upload_session.request_key 唯一，识别同一次初始化意图 |
| uploadId | 后端生成；上传表主键，分片、查询、完成和资产关联均用它 |
| assetId | 视频资产表主键；长期找回视频，与初始化请求键不同 |
| bucket + objectKey | 资产表保存对象位置，MinIO 保存真实字节；本轮通过后端流式读取，不持久保存签名 URL |
| 文件与请求定位信息 | 浏览器 localStorage 只保存定位与核对信息；刷新后仍须用户重选原文件 |

正式结构由 Flyway 的 V1（上传）、V2（解析初始结构）和 V3（派发状态并入处理单元）按序维护；V3 文件为 `V3__merge_parse_dispatch_into_units.sql`，已执行的 V1/V2 不改写。此前讨论中的示意 SQL 不作为独立建表入口。

upload_session 保存文件信息、分片方案、指纹、状态、到期时间和待清理标记。video_asset 保存最终视频摘要与对象位置，upload_id 唯一且关联上传表。不同请求再次上传同样内容不会自动复用资产，摘要没有唯一约束。

## 单实例分片并发

按上传编号映射到 3 个固定槽位。初始化、合并持有会话写锁，清理尝试取得写锁，遇忙留待下轮。上传持有会话读锁，读请求体、校验 SHA-256 后，按上传编号散列值加分片序号映射到 3 个分片互斥锁之一。锁内重新核对 Redis 记录及 MinIO 对象，再写入或复用分片。连续三个序号落到不同分片槽；间隔 3 的序号会争同一把锁。

成功写入或复用对象后，MySQL 仅在新截止时间更晚时更新会话。Redis 的 Lua 在登记分片时取已记录期限与传入期限的较大值，给两个进度键设置同一到期时间。旧会话首次续期时补上元数据字段 `expiresAt`。状态查询持会话读锁，返回查询时 Redis 已确认的分片。MinIO 写入成功、Redis 确认失败时请求返回失败，重传可复用一致的对象。合并取得写锁后仍需核对是否缺片，过期清理取得写锁后仍需重读截止时间。

## 文件身份与分片校验

当前指纹算法为 SHA256_CHUNK_LIST_V1：按会话 chunkSize 分片，逐片计算 SHA-256，按顺序拼接各片的小写十六进制摘要，再对该字符串的 UTF-8 字节计算 SHA-256。它用于绑定原文件与分片方案，不是整文件 SHA-256。

前端保存原会话的分片大小；刷新后服务端默认分片大小发生变化，也先按旧大小核对候选会话。仅凭文件名、大小不能证明是原文件。

后端校验每片实际长度与 X-Chunk-SHA256；完成时复核分片摘要列表、逐片重新读取并校验内容，另计算最终文件真实 SHA-256，保存到 video_asset.sha256。

上传阶段按声明 MIME 接收 MP4/WebM/MOV，不进行容器解码、转码或编码兼容性验证。解析阶段另外调用 FFprobe 检查实际轨道与时长，再由 FFmpeg 解码。浏览器是否能播放还取决于实际编码，下载读取不依赖播放能力。

## Redis 两键结构与 TTL

```text
upload:{U}:meta   Hash：totalChunks、fileSize、chunkSize、fingerprint、receivedCount、expiresAt（毫秒时间戳）、part:序号的摘要
upload:{U}:parts  Set：已成功存储的分片序号
```

不在 Hash 中原生嵌套 Set；根据 uploadId 拼键即可关联。新会话尚无成功片时没有空 Set 是正常情况；已有进度的键丢失、摘要缺失或计数不一致不能按零进度继续。

Lua 同时校验元信息、SCARD、摘要数量和序号，并在同一次执行中记录成功片及两键的绝对到期时间。成功片写入后显式续期，期限与 MySQL 会话规则对齐。2026-11-16 在真实 Redis 3.2.100 上发现多字段 HSET 不兼容，已改为 Lua 内逐字段 HSET；真实集成测试验证初始化、重复片、摘要冲突、非连续成功序号、两键 TTL 续期、缺键拒绝重置与清理。默认跳过外部服务测试，显式运行方法见 README。

MySQL 是最终完成状态的依据。Redis 过期不删除视频资产，也不会自动删除对象存储分片。当前不承诺 Redis 数据意外丢失后的进度自动重建。

## 调用与失败边界

1. 初始化：先以 requestKey 的数据库唯一约束创建或找到会话，再核对文件参数；INITIALIZING 阶段创建 Redis 进度，成功后变为 UPLOADING。Redis 或对象存储初始化失败后仍保留同一请求键，重试可以继续初始化，不能盲目重建已有 UPLOADING 进度。
2. 每轮上传：前端查询进度并求缺片集合，受限并发执行本轮，等所有请求成功、失败或超时后再查下一轮。查询失败暂停；内容冲突或过期不自动重试。前端超时不代表后端停止。
3. 分片写入：后端在有界临时文件中计算摘要，使用 uploads/{uploadId}/parts/{index} 定位对象。对象成功后再写 Redis；对象已成功而 Redis 失败时，可以校验并复用原对象，再次记录进度。
4. 完成：先查 MySQL 资产，已存在就返回同一 assetId；否则检查齐片并进入 FINALIZING，禁止继续写入分片，按序合并到本地临时文件并校验，写入稳定的 videos/{uploadId}/original。
5. 资产入库：对象写入完成后，以短事务新增资产、标记会话 COMPLETED 并设置 cleanup_pending。对象 IO 不放在长数据库事务中。唯一约束只防止重复资产行，不能声称跨系统只执行一次。
6. 重试与找回：FINALIZING 失败可继续完成；最终对象已成功但数据库失败时，不报成功，重试核对稳定对象后复用。数据库已成功但 HTTP 响应丢失或 Redis 清理失败时，按 uploadId 读同一资产；不再依赖 Redis。
7. 读取：视频列表来自 MySQL，页面列出最近 100 条；资产详情和内容按 assetId 查询。内容接口核对 bucket、大小和保存摘要元数据，流式返回，并支持单段 Range。修改存储桶后与历史资产不匹配会明确拒绝读取，不会将旧键发往新桶。

## 主要接口

| 方法与路径 | 输入与输出 |
| --- | --- |
| GET /api/upload-settings | 返回开关和非敏感上传参数，默认关闭时也可读取 |
| POST /api/uploads | requestKey、文件名、大小、类型、指纹 → uploadId、状态和成功序号 |
| GET /api/uploads/{id} | 查询同一会话；完成后返回 assetId，过期返回 410 |
| PUT /api/uploads/{id}/parts/{index} | 原始二进制流及 X-Chunk-SHA256 → 成功 204 |
| POST /api/uploads/{id}/complete | 校验、合并与保存 → 资产记录；重复返回同一资产 |
| GET /api/videos | 最近 100 条资产记录 |
| GET /api/videos/{id} | 单条资产详情 |
| GET /api/videos/{id}/content | 流式读取；单段范围 206，无效范围 416；download=true 使用下载响应头 |

错误响应包含 code、message，区分输入问题、内容冲突、过期及外部服务不可用。外部适配器返回固定中文错误，不将 SDK 的端点或凭据错误原文返回页面。

## 临时数据清理

每 10 分钟进行一轮有限批量检查。过期会话在锁内重新核对最新期限和是否已有资产，只删除对应临时片及未入库最终对象；删除成功后标记 EXPIRED，失败保留可重试状态。已完成资产不在过期删除范围。

成功后的临时清理通过 cleanup_pending 持久标志重试；完成响应重试和调度均可继续处理。清理失败不撤销已保存资产。进程被直接终止时，本地合并临时文件可能遗留在忽略的 work/upload-tmp 中；当前未实现这类本地遗留文件的自动回收。

## 配置与验证边界

通用开发值、产品范围及验收见需求文档；私密连接信息只在外部 dev 文件。资源打包排除 application-dev.*，实际检查 JAR 不应包含私密配置或模板。

本轮已从用户指定的黑马点评 YAML 读取连接配置，仅写入本项目忽略文件。使用独立 vibeteaching 数据库，不修改原业务库。2026-11-16 接通 Redis 6379 与 MinIO 9000，将本机 dev 的上传开关开启；通用配置仍默认关闭。MinIO 管理页面为 9001，应用使用独立桶 vibeteaching-videos。沙箱内网络访问受限，真实服务与浏览器检查在获准的沙箱外执行。

真实联调使用本地生成的 13,080,719 字节 VP8 WebM，按默认 5 MiB 分为 3 片。浏览器上传一片后暂停、刷新并重选，复用同一 uploadId；人为注入一次分片 HTTP 503 后，下一轮先查成功集合且仅补失败片。真实 MinIO 写入、数据库保存、重复初始化与完成、Range 206/416、整文件下载摘要及实际播放均通过。

重启本次应用进程后，新浏览器上下文无 localStorage 续传记录，仍能按 uploadId/assetId 找回同一视频并下载、播放。独立验证进程确认同一 uploadId 只有一条资产、会话 COMPLETED、cleanup_pending=false、Redis 两键与三片临时对象均已清理，最终对象仍存在且大小/摘要与数据库一致。验收视频保留在本机资料库；测试输入、截图及证据在忽略的 work/ 中。

上述结果不包含 2 GiB 性能、Redis/MinIO 服务重启、跨实例协调或所有外部故障的真实环境验证。过期会话的自动清理仍以可控测试为证据，不能混同于本次真实完成后清理检查。

## 独立文字解析的链路

本轮将解析与总结分开：用户提交已保存的 `assetId`，不携带学习目标，也不调用总结模型、RAG 或 Agent。

```text
页面先 GET 找回任务
  → POST assetId + requestKey
  → MySQL 短事务保存任务和带待派发状态的 PREPARE 单元
  → 返回已持久受理的任务编号（不表示识别完成）
  → 定时扫描待派发的 parse_unit，发送到 RocketMQ
  → 消费者短事务领取阶段，数据库事务外执行媒体或识别 IO
  → 逐项保存结果、更新任务汇总状态
  → 页面轮询读取 MySQL 中的任务与文字
```

`PREPARE` 从 MinIO 分块下载原视频到临时文件并核对大小与摘要，使用 FFprobe 检查视频轨道和时长。FFmpeg 提取 16 kHz 单声道 PCM WAV，按约 60 秒分片，每 5 秒抽样一帧，最多 720 帧。图片不放大原画面，最长宽高限制在 2560×1440 范围内。原视频默认解析上限为 2 GiB、60 分钟，单个视频沿用原时间轴。临时盘需容纳原片、音频和截图，每个媒体命令仍受默认 5 分钟超时约束。上传页从服务端读取解析上限，浏览器无法预读时长时仍允许上传，由后台探测实际时长。

时长和预计抽帧数超限时，在识别前明确拒绝，不截掉后半段后报告成功。固定抽帧使用 `fps` 的 `round=up:eof_action=pass`，取采样网格时刻或此前最近的源帧，并保留末尾不足一个间隔的采样点；实际数量与预计不符时明确失败。音频通过重采样保留中间静音和初始音轨延迟，按 FFmpeg 分片 CSV 保存全局起止时间，片尾不超过视频时长。整体 `format.start_time` 超过 ±1 ms 时返回 `MEDIA_TIMELINE_UNSUPPORTED`；缺少整体起点时暂按 0，时长未知仍拒绝。整体非零起点与视频从 0 开始、仅音轨延迟是不同情况，后者已验证可保留前导静音。

预处理产出的 WAV 和 JPEG 先保存到 MinIO `parsing/{taskId}/{attemptToken}/...`，再用一个数据库事务保存其输入定位、时间范围、带待派发状态的处理单元，最后完成 PREPARE。输入保存成功但数据库事务失败时，不会启动对应识别；重试预处理可能生成另一组输入，已有孤立对象的自动回收尚未实现。

## RocketMQ 解析消费并发（2026-12-04）

- `app.parse.consume-thread-count` 默认 4，应用启动时校验有效范围 1–64（本项目暂用保护边界，并非 SDK 或供应商吞吐上限）；修改本地配置后重启应用生效。将 RocketMQ 消费线程池的最小和最大线程数同时设置为该值，消费批大小仍固定为 1。
- 每条消息仍在所属 MQ 消费线程中同步调用 `ParseWorker.consume`，处理完单个有界单元后返回原有消费状态，不再转入额外的业务线程池。PREPARE 完成后才派发 ASR/OCR，各识别单元不要求按序完成。领取、续租与结果写回保留数据库短事务、代数和执行令牌校验。
- 单实例最多同时执行配置数量的消费回调，实际同时运行的解析单元取决于消息供应、单元依赖与外部资源。心跳及 Spring Task 线程池保持不变；观察外部识别限流、FFmpeg/内存占用、同主任务行锁等待以及心跳延迟后再考虑分类型限流或进一步扩容。

## ASR 与 OCR 的接入边界

生产装配采用 `DashScopeAsrClient` 调用阿里云百炼 `qwen-audio-3.1-asr-flash` 的同步非流式接口。每次只读取一个有界 WAV，编码为 `data:audio/wav;base64,...`，通过 HTTP JSON 提交音频内容，显式关闭 SSE，并读取 `output.text`。云端无需访问本机 MinIO，因此不需要为该协议公开 MinIO 或生成云端可达音频 URL。本轮未引入 Spring AI 或 LangChain4j；`AsrClient`、`OcrClient` 分离业务与厂商协议。

ASR HTTP 客户端关闭连接失败自动重放与重定向。鉴权或明确请求拒绝记失败；429 作为可重试限流；连接/响应中断、5xx、异常或不完整成功响应按 `UNCERTAIN` 处理，不自动再次提交。供应商已返回文字而数据库保存失败时，任务不会记成功；执行期限恢复后仍按 ASR 不确定结果处理，无法承诺保存丢失的文字或外部恰好调用一次。

画面识别默认使用本机 Tesseract 和 `chi_sim+eng`。显式设置 `app.parse.ocr-provider=qwen` 后，`DashScopeOcrClient` 通过百炼 OpenAI 兼容非流式接口调用 `qwen3.5-ocr`。一次提交一个有界 JPEG 或 PNG 的 Data URL，读取 `choices[0].message.content`。结果保存到 `parse_unit.result_text`，空文字是成功空结果。云端权限或额度拒绝标为失败，429 按既有上限重试。请求中断、5xx 或无法确认完整结果时进入 UNCERTAIN。百炼配置默认复用问答地址和密钥，也可单独覆盖。两种 OCR 的解析版本分别计算，历史任务和结果可查看，使用不同配置时可从原视频发起新任务。

ASR 单元的起止时间来自音频片段范围。OCR 的 `startMs=endMs` 表示抽样画面时间。Java 从已保存的 OCR 原文派生检索副本，整理空白、去除不可见格式字符，合并同一窗口中的重复转录，再用于向量化、关键词匹配和重排。引用使用原始转录的逐字摘录和原采样时间。

2026-11-17 的独立工具检查已实际运行 FFmpeg/FFprobe 9.0.2、Tesseract 5.5.3.20260724 和官方 `tessdata_fast` 中英文模型。`scripts/SetupMediaTools.ps1 -Offline` 校验固定下载摘要、便携提取并识别程序绘制截图；运行证据位于忽略的 `work/tools/media/evidence/`。未修改全局 PATH、注册表或系统服务，也未执行安装器。工具来源为 [FFmpeg 官网指向的 Gyan 构建](https://www.gyan.dev/ffmpeg/builds/)、[Tesseract 官方安装文档](https://github.com/tesseract-ocr/tessdoc/blob/main/Installation.md)指向的 [UB Mannheim](https://github.com/UB-Mannheim/tesseract/wiki)，归档解包器来自 [7-Zip 官方发行](https://www.7-zip.org/download.html)。

该 Windows Tesseract 版本使用含中文的语言目录绝对路径时实际报错，生产适配器用 stdin、固定工作目录和相邻语言目录规避。曾在课程截图中把 `taskId/assetId` 的 `I` 读成 `l`、漏掉 `video_asset` 的下划线。

显式开启的真实媒体集成检查共 6 项已通过，使用真实 FFmpeg/FFprobe/Tesseract 和内存对象存储，不调用付费 ASR：6 秒无音轨视频的 0/5 秒实际画面与尾帧、65 秒静音保留及 60 秒跨片、5 秒延迟音轨的前导静音、时长/抽帧数量超限拒绝、整体 7 秒非零起点拒绝、中英语言加载及英文样例识别。另有真实子进程超时后 PID 已退出、文件可立即删除的检查。具体执行方式和证据见 tasks.md。

## 解析标识、持久化与状态

| 标识或内容 | 保存位置与用途 |
| --- | --- |
| 解析 `requestKey` | 浏览器在提交前写 localStorage；`parse_request` 唯一绑定任务，同键换资产或解析配置拒绝 |
| `taskId`、`assetId`、解析配置指纹 | `parse_task`；`asset_id + profile_version` 唯一，不同请求键也可复用同一任务 |
| PREPARE / ASR / OCR 单元 | `parse_unit`，记录序号、代数、尝试数、输入对象、时间、文字、错误与执行期限 |
| 消息派发状态 | 同一行 `parse_unit` 的 `dispatch_attempts`、`next_dispatch_at`、`dispatched_at`；MQ 消息只携带任务、阶段、序号、代数，不携带媒体、文字或密钥 |
| 原视频、可恢复识别输入 | MinIO；已完成资产仍用原 `bucket + objectKey`，解析输入单独位于 `parsing/` 前缀 |
| 本地媒体工作文件 | 忽略的 `work/parse-tmp`，单次调用结束尝试清理；强制退出遗留的自动回收尚未实现 |

解析配置指纹包含服务地址、模型、音频分片、抽帧方案与 OCR 命令等影响输出的配置；不包含 API key，轮换密钥不会单独触发重新解析。工作者发现任务配置指纹与当前配置不同时拒绝静默使用新配置执行；历史读取优先当前配置任务，没有时可以返回该资产最近任务。

任务状态为 `QUEUED / RUNNING / SUCCEEDED / PARTIAL / FAILED`。单元状态另外包含 `SKIPPED / UNCERTAIN`：存在活动单元时任务保持等待或处理中；全部结束后，有失败且至少一项识别成功为 PARTIAL，没有识别成功为 FAILED；没有失败或不确定项为 SUCCEEDED。空文字仍是成功保存的识别结果。

## 处理单元派发、消费确认与恢复

1. 创建任务、请求绑定和带派发状态的 PREPARE 在同一短事务中提交。`ParseDispatchScheduler` 默认每轮间隔 2 秒，扫描最多 20 个状态为 QUEUED、`dispatched_at` 为空、执行与派发时间均到期的单元，发送到 RocketMQ。Broker 确认成功后按单元与当前代数记录 `dispatched_at`；失败则增加 `dispatch_attempts` 并推迟 `next_dispatch_at`。这三项均在 `parse_unit`，没有独立发件表。
2. 消费者按 `taskId + kind + unitIndex + generation` 条件领取 QUEUED 单元，写入执行令牌与期限；同消息重复到达、阶段已完成或代数过期时无法再次领取。长耗时 IO 不持有数据库锁；保存结果再次检查代数、RUNNING 状态和令牌，旧工作者不能覆盖恢复后的结果。
3. 单条消息在当前消费者线程中执行有界阶段，并完成数据库保存或失败交接后才返回成功；未能持久交接的运行异常交给 MQ 重投，数据库恢复扫描同时兜底。不会将工作丢进线程池后立即确认成功。
4. 运行期间心跳延长执行期限，默认租期 5 分钟。RUNNING 超时后，PREPARE 和已确认的本地 OCR 增加代数并重新排队；ASR 及可能已调用云服务的 OCR 转为 UNCERTAIN。旧消息和旧执行令牌失效。
5. QUEUED 超过默认 10 分钟仍未领取时，清空同一行的 `dispatched_at` 并将 `next_dispatch_at` 设为当前时间，按同一代数补发；原排队消息继续有效，避免不断废弃老消息导致长队列饥饿。补发本身不执行识别，也不增加业务尝试数。
6. 可确认的暂时业务失败默认间隔 10 秒、最多尝试 3 次；手动重试仅重排 FAILED/UNCERTAIN 单元并保留成功项，存在 UNCERTAIN 时 API 要求 `confirmUncertain=true`。恢复与消息重投不构成跨系统原子事务或端到端 exactly-once。

发送回执只更新当前代数且仍为 QUEUED 的单元，旧代数回执不能覆盖重试后的派发状态。如果消费者已经领取或完成，晚到的发送回执可以忽略。发送成功但本地回执未保存时仍可能补发；领取条件拒绝重复执行。`dispatch_attempts` 记录发送失败次数，原有 `attempts` 记录实际领取执行次数，两者不能混用。重试增加代数时会重置发送字段；QUEUED 超时补发则保留代数。

## 从独立 Outbox 合并到处理单元（2026-11-19）

代码检索确认独立 Outbox 仅供解析使用，没有其他接口或业务订阅方。每个处理单元同时只存在一个有效执行代数，因此将当前代数的派发记录直接保存在单元行，减少独立表及关联查询。仍保留总任务和请求绑定表；“合表”指 `parse_unit` 与 `parse_outbox` 合并，不是将全部业务压成一张表。

Flyway 是数据库版本迁移工具；V3 是第三号迁移文件，不是 Flyway 软件版本。已执行的 V1/V2 保持原样，新增 `V3__merge_parse_dispatch_into_units.sql`。Flyway 在 `flyway_schema_history` 记录版本与校验值，启动时按序执行尚未应用的迁移；已应用的版本不应通过修改旧文件来重写。[版本迁移规则](https://documentation.red-gate.com/fd/versioned-migrations-273973333.html)

本次采用单实例停机升级，不是零停机双写迁移：

1. 停止旧应用，确认没有 RUNNING 单元；将独立数据库现有七张表的结构与数据快照保存到忽略的 `work/`，不复制连接凭据到文档。
2. 在 `parse_unit` 增加三个字段：发送失败次数 `dispatch_attempts`、下次可发送时间 `next_dispatch_at`、发送确认时间 `dispatched_at`，并增加派发扫描索引。
3. 按 `(task_id, kind, unit_index, generation)` 匹配旧发件记录，将 `attempts / next_attempt_at / sent_at` 回填到新字段。必须匹配代数，防止旧一轮已发送记录抑制新一轮待执行工作。
4. 没有当前代发件记录的单元，发送失败次数取 0、发送确认时间为空、下次发送时间取 `next_run_at`。只有 QUEUED 单元会被扫描，成功、失败、不确定、跳过或运行中的单元不会因默认值而重发。
5. 回填后删除 `parse_outbox`；保留任务、请求绑定、单元状态、原文、输入对象、执行次数、代数、租约与原有时间字段。旧代数的逐条发送历史不再保留，迁移前快照用于核对和必要的人工恢复。
6. 在应用恢复前，比较原有业务数据、当前代发送字段、旧表移除和 Flyway 版本。再启动新代码，检查历史结果读取与新的消息派发。具体实测范围见 tasks.md。

MySQL DDL 可能隐式提交，不能把整个 V3 当作失败后自动完整回滚的业务事务。中途失败应保持应用停机，检查已执行到哪一步，再据快照修复或前向补齐；Flyway `repair` 只处理迁移记录，不能替代数据恢复。本轮没有执行恢复演练，也不能直接将升级后的库交给依赖旧表的旧应用运行。[迁移事务边界](https://documentation.red-gate.com/fd/migration-transaction-handling-273973399.html)

面试口述示例：我先确认 Outbox 只有视频解析一个使用方，且每个处理单元只有一个有效代数，于是把消息派发状态合并到单元表，定时扫描待派发单元继续走 MQ。数据库通过新增 Flyway V3 升级，先停旧实例并保存快照，再按任务、阶段、序号和代数回填发送状态，最后移除旧表。升级不改识别原文，也不重新调用 ASR。验证重点是旧库升级后结果不丢、退避时间保留、旧代回执不能污染新代，以及重复消息不会重新执行成功单元。这次是停机迁移，不能包装成生产零停机迁移或端到端恰好执行一次。

## 本地 RocketMQ 运行方式

本轮已实际执行 RocketMQ 5.3.4 的 `scripts/SetupRocketMq.ps1` 和 `scripts/StartRocketMq.ps1`，下载、运行数据和日志保存在忽略的 `work/` 下。NameServer 9876、Broker 10911 及兼容端口 10909 仅监听 loopback。启动脚本创建或核对本地解析主题，停止脚本只操作 PID 与命令行均匹配当前项目的进程。

本地单 Broker 通过 SPI 加载 `LocalOnlyHaService`，不启动 HA 副本复制服务，10912 不监听；`LocalRocketMqBroker` 在启动前核对扩展是否生效。该方式仅用于本机单 Broker 实验，不能作为集群或主从复制配置使用；本机刷盘与持久任务派发状态也不能替代副本容灾。MQ 停机与恢复的具体实测结果由 tasks.md 记录。

## 解析接口与页面

| 方法与路径 | 输入与输出 |
| --- | --- |
| GET /api/parse-settings | 开关、配置可用性、中文原因及非敏感时长/抽帧参数，不返回密钥或厂商原始错误 |
| POST /api/videos/{assetId}/parse | `{requestKey}` → 任务及单元视图；等待或运行中为 202，已结束任务为 200；两者都不单独表示识别成功 |
| GET /api/videos/{assetId}/parse | 当前配置任务，或该资产最近历史；尚未开始为 `PARSE_NOT_STARTED`，资产不存在为 `ASSET_NOT_FOUND` |
| GET /api/parse-tasks/{taskId} | 任务汇总状态、每项识别文字、时间和失败说明 |
| POST /api/parse-tasks/{taskId}/retry | `{confirmUncertain}` → 仅重排允许重试的失败项；活动任务直接返回当前状态 |

`ready` 检查必需配置、指定模型/协议和本地可执行文件是否存在，不是服务健康或识别成功承诺；Broker 暂不可用时，配置齐备的任务仍可持久受理并等待重连。缺少工具或配置时页面禁用新建和重试，不做固定响应假解析。只要上传服务和数据库启用，解析开关关闭仍可 GET 历史。

页面只持久保存解析请求标识，不用浏览器进度作为事实。每次提交前先 GET，POST 响应丢失后再次核对；查询失败时暂停、保留最近结果，不按空任务重建。页面分别展示音频分片和截图时刻；存在 UNCERTAIN 时提供说明和明确的可能重复计费按钮。识别内容使用 `textContent`，不当作 HTML 执行。

## 私密解析配置与验证边界

真实配置仍仅放在被忽略且不跟踪的 `config/application-dev.yaml`，文档与示例只记录键名或占位值。新增键为 `app.parse.enabled`、`nameserver`、`ffmpeg-command`、`ffprobe-command`、`ocr-command`、`asr-url`、`asr-model`、`asr-api-key`；通用时长、大小、重试和目录参数在 `application.yaml`。启动继续显式选择 dev，不能将本轮真实凭据或完整 Data URI 写入日志、文档或提交。

当前自动化覆盖 H2 上正式迁移与真实仓储，默认测试中的 MQ/识别/存储故障使用可控替身；另有真实短音频 ASR、独立本地工具和上述真实媒体集成检查。

完整链路已使用 8.189 秒普通话本地 TTS 与课程截图组成的视频，经过真实 RocketMQ、MySQL、MinIO、本机媒体工具、百炼和浏览器，任务最终为 `SUCCEEDED`，保存 1 个 ASR 单元共 37 字、2 个 OCR 单元共 233 字。重启应用后，新浏览器仅发 GET 请求，仍读回同一 `taskId` 和已保存文字。这里分别验证了识别、持久化、页面展示与重启读取，没有据此证明长视频吞吐、所有外部故障或所有中文画面的识别质量。

详细命令、MQ 停机恢复结果、故障注入范围及未完成验收统一以 tasks.md 为准。

## 与参考 DOVideo 源码的差别

2026-11-16 至 2026-11-17 对照本地 DOVideo-AI 参考仓库的上传与分析代码。以下为静态源码对比，未启动该参考项目，也不把静态可见的失败窗口当成已复现故障。

| 项目 | 当前 VideoSight | 本机 DOVideo 参考代码 | 选择原因与代价 |
| --- | --- | --- | --- |
| 刷新重选文件 | 逐片 SHA-256 形成内容指纹，保留会话原分片大小 | 以用户、文件名、大小、lastModified 查本地续传记录 | 按内容核对原文件；开始前需要完整读取一遍文件 |
| 初始化幂等 | 浏览器先保存 requestKey，SQL 唯一键返回原会话 | 每次初始化生成 uploadId，拿到响应后再存浏览器 | 覆盖初始化响应丢失后的重试 |
| 上传编号找资产 | SQL 持久关联 uploadId 与唯一资产 | 媒体资产记录保存在 MySQL，但 uploadId 到 mediaId 的完成回执在 Redis 保留 25 小时 | 让该编号的长期召回不依赖临时回执；两边都能通过媒体资产列表读取已保存视频 |
| 补传 | 每轮重新查进度，等本轮结束后只补缺片 | 分片内部指数退避并带随机抖动重试 | 遵循用户确认的按轮流程，以服务端已确认集合裁决 |
| 进度写入 | Lua 同时校验片号、摘要、数量与两键期限 | MinIO 成功后 SADD，再分别续期元数据与片号集合 | 减少 Redis 内部分更新；仍没有跨 MySQL/MinIO/Redis 的原子事务 |
| 并发与归属 | 单用户、单实例，3 个本地锁槽位；会话读写锁协调上传与合并/清理，分片互斥锁保护同一对象 | 用户归属校验、Redisson 合并锁 | 同一会话连续 3 片可并行写 MinIO；同槽的分片确认或会话独占操作可能排队 |
| 解析与总结 | 本轮独立解析并保存文字，未接总结 | 上传与分析为独立入口；分析经 RocketMQ 派发，先构建 ASR/OCR 上下文再运行 Agent | 先验证解析、保存与重新读取，再决定后续总结接口 |
| ASR 协议 | 固定 WAV 分片，经百炼 Data URI 同步接口提交；不依赖云端访问 MinIO | 约 60 秒 MP3 分片，通过可配置 HTTP multipart 上传并读取 text | 借鉴直接传文件内容，按实际选定厂商适配，不凭工具类名假设协议相同 |
| OCR | 默认 Tesseract，可配置百炼 `qwen3.5-ocr`；固定 5 秒采样，数量有界 | Tesseract，场景变化及 30 秒补帧，再做相似帧过滤 | 固定采样有明确的上限，可能重复取帧或漏掉两次采样之间的短画面 |
| 持久接单 | MySQL 任务、单元及派发状态同事务；可重复发送和恢复扫描 | Redis active 后直接投递 MQ，解析完成后保存 Context/Checkpoint | 补任务已保存但消息未发出的窗口，单元同时保存执行与派发状态 |
| 解析检查点 | 每个音频片/抽样画面独立保存和局部重试 | 整体 Context 完成后保存；后续 Agent 有 Checkpoint 恢复路径 | 减少已完成识别重跑，但不能消除外部成功而本地未保存的窗口 |
| 互斥与恢复 | 短事务领取、执行期限和代数；ASR 未知状态停等明确确认 | active 标记、内容级与分析级 Redisson 锁，按结果和 Checkpoint 复用 | 学习持久任务可靠性，不复制本轮尚不需要的用户/Agent锁层次 |

对应参考文件为 `client/src/chunkUpload.js` 及服务端的 `ChunkUploadService`、`AnalysisController`、`AnalysisDispatchService`、`VideoContextService`。当前参考源码使用 RocketMQ；其他分支或检出目录不一定相同。

## 召回对照实验

使用独立的 Node.js 脚本直调百炼 OpenAI 兼容 Embedding API，固定模型为 `qwen3.7-text-embedding-flash`，使用默认 1024 维密集向量。脚本读取 `scripts/fixtures/retrieval-course.json` 中的模拟 ASR 原文、按时刻标记的 OCR、人工小标题、摘要、关键词和问题，完整向量与逐题检索结果分别写入忽略的 `work/retrieval-experiment/vectors.json` 和 `results.json`。外部调用失败时停止并返回错误，已有缓存用输入文本与模型的摘要校验后才能回放。

| 实验 | 固定条件 | 变化项 |
| --- | --- | --- |
| 排序比较 | 同一课程、同一批约 60 秒片段、同一原问题向量和 ASR/OCR 原文向量 | 37sAgent 式向量与 TF-IDF 各取前 20、RRF 融合（常数 60）；DOVideo 式按语义相似度 0.60、普通词命中率 0.25、画面词命中率 0.15 加权 |
| 向量文本比较 | 同一问题向量、片段边界、RRF 以及基于 ASR/OCR 原文的 TF-IDF 排名 | 片段向量的输入分别使用小标题、摘要＋关键词、ASR/OCR 原文 |

加权方案沿用 DOVideo 普通词查摘要、关键词与 ASR、画面词查 OCR 的思路。由人工根据问题给出两组固定检索词，所有方案使用同一个原问题向量。两种方案同时体现关键词打分和融合方式的差异。实验在统一片段粒度上直接排序，DOVideo 的五分钟粗分块和二级证据排序属于另一个验证变量。排序阶段输出候选，即使没有正确证据也会给出结果；无答案题单独保留，供检查误召回。

Embedding 将单条文本转换为可存储和复用的向量，使用余弦相似度从语料找候选。Rerank 将问题和候选原文一并提交，让模型逐条判断相关性，返回候选序号与分数。候选足够少时可以直接对全量片段打分。片段增多后，每题需要提交的文本和模型处理量随之增长，可以先由向量或关键词检索筛出候选。 [百炼 Embedding 接口](https://help.aliyun.com/zh/model-studio/embedding-interfaces-compatible-with-openai) · [百炼文本排序接口](https://help.aliyun.com/zh/model-studio/text-rerank-api)

`--rerank` 复用上一轮缓存的原文向量和问题向量，按同一套加权规则为每题取前 10 段。基线直接取其中前三，重排组经 DashScope HTTP 提交原问题和这 10 段 ASR/OCR 原文，再取重排前三。程序检查返回序号与输入片段一一对应，失败时终止当前实验。逐题候选 ID、分数和耗时保存在忽略的 `work/retrieval-experiment/rerank-results.json`。

本地召回耗时从缓存向量就绪后计到取得前 10 段。重排新增耗时包括构造请求、网络往返、服务端处理、解析响应和映射片段 ID。两个路径都使用缓存向量，计时范围到返回排序结果为止。请求按题串行，百分位按本次 25 道题计算。

`--rerank-all` 保留上述两种路径，并增加直接发送全部片段的第三种路径。全量请求按样例中的片段顺序提交原文，计时从构造请求开始。每题串行测量两次重排，奇偶题交换两次请求的先后。每条路径单独计时，前 10 段重排路径耗时为本地加权加上该路径自己的接口耗时。文件 `rerank-comparison.json` 保留三组汇总、每题候选、分数、耗时及分组 token 总数。

## 单视频问答与 AgentLoop

单轮入口为 `POST /api/videos/{assetId}/ask`，请求为 `{"question":"…" }`。服务读取该资产的已结束解析任务，从已成功保存的 ASR/OCR 按起始时间归入 60 秒窗口。相同窗口内的重复 OCR 文字保留最早一帧。读取到部分完成任务时可利用已有文字，并在响应中标明解析不完整。有输入时每段语音最多取 2,400 字符，每帧 OCR 最多取 800 字符。

`video_search_vector` 使用 `asset_id + content_key` 唯一保存密集向量数组。`content_key` 是对百炼服务地址、向量模型名和窗口检索文本计算的 SHA-256 哈希值，用于复用向量。当前没有生成或保存单个 `parse_unit` 的内容总结。首次提问时按需生成缺失向量，重复请求和应用重启可复用已写入的向量。输入变化后按新键读取，旧向量暂可保留。原文、状态和时间以 `parse_unit` 为准。数据库读写失败会返回明确错误，已经成功写入的单个向量仍可在下一次复用。

构建窗口时，从 OCR 原文派生检索文本。Java 去除 BOM 和零宽空格，将行内连续空白合为单个空格，去掉汉字间多余空格，统一换行并跳过空行。同一窗口内清洗后完全相同的转录保留最早一帧。字段名的大小写、数字、代码符号和疑似误识字按原样保留。清洗后的副本进入片段向量、OCR 词匹配和 Rerank。召回结果仍映射到保存的 OCR 证据及其时间，回答引文继续由原文校验。首轮问答按需建索引，因此清洗发生在首次向量化之前。

Java 为问题计算一次向量，用 `0.60 × 余弦相似度 + 0.25 × 语音词命中率 + 0.15 × 画面词命中率` 排序。自动提词保留英文标识符，对中文使用双字词和常见问法过滤；画面词使用代码标识符及与画面问题有关的词。前三窗口的原文交给百炼非思考模式生成结构化回答。Java 校验每条引用的证据 ID 和原文子串，按存储的来源、时间回填响应。模型负责判断证据是否能回答问题，当前校验保证引文存在，语义上的支持程度仍需用实际问答评估。 [百炼结构化输出](https://help.aliyun.com/zh/model-studio/qwen-structured-output)

资料库的提问表单使用 `POST /api/videos/{assetId}/ask/agent`，请求字段为 `question`，原 `/ask` 保留单轮基线。AgentLoop 复用现有解析结果、MySQL 向量和加权排序。单个请求的选定资产、窗口及向量、子问题、候选、审查结论与补证状态由 Java 在本次请求内承接。

百炼调用复用 OkHttp 适配器。单轮作答及 Agent 的规划、作答和审查共用 `app.qa.answer-model`，默认使用 `qwen4-max`，沿用非思考模式。向量化继续使用 `qwen3.7-text-embedding-flash`，补证重排继续使用 `qwen3.7-text-rerank`。仅切换问答模型不需要重新解析视频或重建窗口向量。

对 `qwen4-max`，适配器通过 [百炼 JSON Schema](https://help.aliyun.com/zh/model-studio/qwen-structured-output) 的严格模式分别约束三个节点。规划返回 `questions`，作答返回 `status` 和 `items`，审查还要返回 `nextQuery`，无需补查时填空字符串。其他配置的问答模型沿用 JSON Object 模式。程序继续核对状态、结论数量、引用 ID 和逐字引文，格式有效不能保证语义正确。首轮返回格式无效时报告 `QA_INVALID_MODEL_RESPONSE`，补查阶段失败时保留首轮已审查结果。

1. Planner 输出一至三个有序的子问题，Java 校验长度与重复项。没有已保存的可用文字时直接返回证据不足。
2. Executor 首轮对每项以加权得分取前三窗口。模型生成结论和引文，Java 校验引用属于当前候选并回填来源与时间。
3. Critic 收到原问题、当前子问题、草稿和候选原文。仅审查当前子问题，结合原问题保留对该项的明确要求。分别判断结论是否被原文支持、是否给足所问信息。询问字段原名等具体值时，原文只提供去哪里看，视为仍缺具体值。若问题本来就问查看位置，有依据的位置即可回答。支持程度来自模型判断，原文子串和证据 ID 由程序再次校验。
4. Java 仅调度一轮补证。使用缺口描述定向加权召回，取前十窗口交给 Rerank，再取重排前三。补查原文与首轮原文按证据 ID 合并，Executor 和 Critic 只处理对应的子问题。补证失败保留首轮已经审查的结果，补证后仍缺证据时逐项显示。页面区分未额外补查、已补查和补查失败。

### 按一次 Agent 问答排查

`POST /api/videos/{assetId}/ask/agent` 返回 `X-Trace-Id`。过滤器用 MyBatis-Plus 的雪花生成器发号，按十进制字符串传递，结束时恢复线程原有的 MDC。单实例默认 `app.qa.trace.worker-id=0`、`app.qa.trace.datacenter-id=0`。多实例需为每个同时运行的实例分配不同的二元组，每项范围为 0–31。时钟回拨等发号异常会记录告警并使用带 `fallback-` 前缀的 UUID，问答继续执行。

默认文件为应用工作目录下的 `logs/agent-trace.jsonl`，可通过 `app.qa.trace.directory` 指定目录。每行是独立的 UTF-8 JSON，按天或 10 MB 滚动，归档保留 7 天、总量上限 100 MB。可在浏览器网络面板复制响应头后用 PowerShell 读取：

```powershell
$traceId = Read-Host '粘贴 X-Trace-Id'
Get-Content -Encoding UTF8 .\logs\agent-trace.jsonl |
    ConvertFrom-Json | Where-Object traceId -eq $traceId |
    Select-Object timestamp, node, event, subquestionIndex, round, durationMs, errorCode
```

节点起止记录共享 `spanId`，`parentSpanId` 指向父节点。子问题编号从 1 开始，首轮为 1、补证为 2。`weightedRanking.candidates` 按加权分数降序保留前十，`selectedStartMs` 为实际所选窗口。重排分数使用从 0 开始的候选序号，重排后选择及最终引用可由窗口起始毫秒和证据 ID 对照。向量缓存记录不同内容摘要的命中和缺失数。外部调用记录模型名、上游响应状态、耗时，以及接口报告的 Token 数；缺失用量字段表示未知。

排查失败先看 `failed` 和 `validationRejected`，再看 `fallback` 和 `subquestionResult`。例如重排失败但保留首轮结果时，外层 HTTP 可以正常结束。排查效果先看候选是否包含正确窗口，再比较草稿、审查和最终引用，并用人工标注复核模型判断。

默认关闭正文记录。在获准用于调试的样本上可设置 `app.qa.trace.include-text=true`，记录限长的提问、子问题、草稿结论、审查结论和补查词。常见 Bearer、sk 密钥格式、手机号及邮箱会遮盖；自由文本仍可能含个人信息。请求头、模型请求体、完整证据、向量、引文和响应体均不作为通用日志输出。

### 单次问答诊断摘要

`AgentTrace` 在请求线程内保留摘要需要的结构化事件；`AgentDiagnostics` 在回答返回之前按 Span 和子问题汇总为响应中的 `diagnostics`。受控异常处理也返回同一结构，未启用追踪时可省略摘要或返回空值。此路径沿用原问答和日志埋点，无额外模型请求、日志文件扫描与独立持久化要求。

- `processingMs` 从追踪过滤器开始到摘要生成，包含本次问答准备与业务执行时间，不含之后的响应序列化和网络传输。分类模型耗时只累计 `model.*` 外部调用 Span；最慢单次由这些 Span 比较。它包含 HTTP 失败的调用，不与父节点的耗时重复相加。
- Token 使用量优先取 `total_tokens`，或接口已报告的完整输入输出数之和。只汇总可确定的完整用量并显示覆盖次数；没有完整用量时报未知。
- 子问题按首轮状态、最终状态与补证状态展示。最终引用的证据 ID 与首轮、补查加权前十窗口对应，重排名次使用原候选下标映射。未进入记录范围时不推断精确名次。多个证据来自同一窗口时合并展示。
- 同一失败向外层抛出时优先展示具体失败节点，保留补证降级状态。Java 引文校验失败显示拒绝原因；原有错误码与 HTTP 状态保持。没有可用窗口时显示无证据、模型调用数为零。
- 页面诊断摘要默认折叠，含异常时展开并在标题突出异常。只显示诊断字段，完整日志仍可通过 Trace ID 定位。页面继续使用原回答证据跳转。
- 规划后的子问题文本只在本次请求内存中保存并随诊断返回（含失败响应），不影响详细文本日志的默认关闭策略。未完成的问题不计入补证完成数，也不声称有最终引用。
- 问答模型客户端的连接、读取和写入超时与单次调用整体超时使用同一配置，默认 120 秒；页面整体等待上限为 60 分钟，覆盖多个子问题、补证和向量化批次的串行调用。超时不代表服务端一定未计费；用户切换视频或关闭问答仍会停止页面等待。

## 保留的学习方向

T01 基线及上传已验证。2026-11-12 的字幕总结方案和 2026-11-13 的上传讨论保留为历史背景。字幕总结和多轮记忆仍为后续方向。
