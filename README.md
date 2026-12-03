<div align="center">

# DevRoom

**给独立开发者的多 Agent 方案评审室**

把一个还没想透的功能发进群，让产品、后端和测试 Agent 接着讨论。你可以随时补充约束、点名追问，最后生成一份评审草稿。

![Java 21](https://img.shields.io/badge/Java-21-0B1220?style=flat-square)
![Spring Boot 3.5](https://img.shields.io/badge/Spring_Boot-3.5-234436?style=flat-square)
![REST and SSE](https://img.shields.io/badge/REST_%2B_SSE-live-075985?style=flat-square)
![Development status](https://img.shields.io/badge/状态-Web%20工作台-312E81?style=flat-square)

[快速启动](#快速启动) · [项目与消息 API](#项目与消息-api) · [评审记录 API](#评审记录-api) · [个人助理 API](#个人助理-api) · [体验一场评审](#体验一场评审) · [运行机制](#运行机制) · [测试与验收](#测试与验收)

</div>

## 一个具体场景

你准备给活动报名加候补队列。产品 Agent 先提出取消后按队列递补，后端 Agent 接着分析最后一个名额如何分配，测试 Agent 把「确认提交与过期任务同时发生」变成验收用例。讨论途中，你可以补上一句「只做站内确认」，或直接 `@后端` 追问。评审结束时，草稿汇总候选方案、待确认问题和验收项。

![DevRoom 评审室界面原型，左侧为评审列表，中间为讨论区，右侧为成员与评审记录](docs/assets/review-room-prototype.jpg)

*评审室设计原型。启动 DevRoom 后即可从浏览器打开工作台。*

## 当前可用能力

| 能力 | 当前实现 |
| --- | --- |
| 项目、房间和群聊 | 在项目内创建和查看评审室。用户和三个角色共用一条按序保存的消息流。 |
| 点名和插话 | 识别 `@产品`、`@后端`、`@测试`；用户提交新消息或暂停后，上一轮迟到的模型响应会被丢弃。 |
| 实时更新 | SSE 推送带版本的房间快照，可用同一接口重新订阅当前状态。 |
| 评审草稿 | 从近期讨论生成带来源的结构化草稿。人工编辑后可确认决定和创建待办，未解决问题继续待定。 |
| 两种模型模式 | 默认使用内置演示样例。配置服务端密钥后，可请求兼容 OpenAI Chat Completions 的模型。 |
| Web 工作台 | 在同一页面操作项目、评审室和个人对话，按来源跳到原群消息。 |

## 快速启动

需要 **JDK 21** 和 **Maven**。在包含 `pom.xml` 的项目根目录运行命令。默认 API 基址为 `http://127.0.0.1:8080/api`，下文的命令行示例使用 `curl`。

```bash
ROOM_MODEL_KEY= mvn spring-boot:run
```

服务启动后打开 [DevRoom 工作台](http://127.0.0.1:8080/)。页面和 API 由同一个 Spring Boot 服务提供。

首次运行需要 Maven 下载依赖。若 Spring Boot Maven 插件的依赖尚未缓存，但编译和运行依赖已缓存，可以直接运行应用主类。

若首次启动只因 Maven Central 连接中断，使用 `ROOM_MODEL_KEY= mvn -U spring-boot:run` 立即重试下载。文件型 H2 只供一个 DevRoom 实例使用。遇到 `The file is locked` 时，先检查已有服务是否仍在运行，保留原数据库文件。

```bash
mvn -o -B compile org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile=target/devroom-runtime-classpath &&
ROOM_MODEL_KEY= java -cp "target/classes:$(cat target/devroom-runtime-classpath)" \
  dev.reviewroom.ReviewRoomApplication
```

服务开始监听后，在另一个终端确认演示模式和房间列表。

```bash
curl -fsS http://127.0.0.1:8080/api/settings
# {"demo":true}
curl -fsS http://127.0.0.1:8080/api/projects
```

<details>
<summary>环境变量、数据库初始化与真实模型</summary>

使用默认配置可以直接启动。需要覆盖配置时，将 `.env.example` 复制成 `.env` 后编辑。在项目根目录执行 `set -a; . ./.env; set +a` 导出配置，然后启动。接入真实模型时直接执行 `mvn spring-boot:run`，以使用已导出的 `ROOM_MODEL_KEY`。

| 环境变量 | 用途 | 默认值 |
| --- | --- | --- |
| `ROOM_BIND` | HTTP 监听地址 | `127.0.0.1` |
| `ROOM_PORT` | HTTP 端口 | `8080` |
| `ROOM_DB_URL` | JDBC 连接地址 | `jdbc:h2:file:./data/review-room` |
| `ROOM_DB_USER` / `ROOM_DB_PASSWORD` | 数据库凭据 | `sa` / 空 |
| `ROOM_MODEL_URL` | 完整的 Chat Completions 地址 | `https://api.openai.com/v1/chat/completions` |
| `ROOM_MODEL_NAME` | 模型标识 | `gpt-4o-mini` |
| `ROOM_MODEL_KEY` | 服务端模型密钥。留空时启用演示模式 | 空 |
| `ROOM_MODEL_TIMEOUT_MS` | 单次模型调用的超时，包含后台排队时间，单位毫秒 | `35000` |
| `ROOM_WORKER_ENABLED` | 是否处理 Agent 回合。设为 `false` 可独立验收消息 API | `true` |

默认使用文件型 H2，数据写入 `data/review-room.mv.db`。从同一工作目录以同一 JDBC 地址重启会继续使用原数据库。启动时先补建缺失的表，再迁移已有房间。旧房间归入 `default`（默认项目），保留房间 ID、消息、序号和原请求 ID。重复启动会继续使用同一个默认项目和已有数据。

切换到 MySQL 时，先由管理员建库，例如 `CREATE DATABASE devroom CHARACTER SET utf8mb4;`，并给应用账号该库的建表、变更表结构、建立外键和读写权限。再按配置示例替换 JDBC 地址、用户和密码。应用会在已有库中初始化并迁移表。

后端沿用 Spring Boot 3.5.4、Spring JDBC、H2 2.2.224 和 MySQL Connector/J 9.3.0。H2 让演示无需另起数据库。模型继续使用已有的 JDK `HttpClient` 适配器接入兼容 Chat Completions 的端点，本阶段无需引入 Spring AI。真实模式会向配置的端点发送角色指令、房间标题、最近 24 条房间消息和所属项目的约束。

</details>

### 从干净数据库启动演示

运行以下命令会在新建的临时目录中初始化独立文件库。要演示重启保留数据，停止应用后，在同一个终端重新运行最后一条命令。

```bash
mvn -B clean verify
demo_dir=$(mktemp -d "${TMPDIR:-/tmp}/devroom-demo.XXXXXX")
ROOM_DB_URL="jdbc:h2:file:$demo_dir/review-room" ROOM_DB_USER=sa ROOM_DB_PASSWORD= \
  ROOM_MODEL_KEY= ROOM_PORT=18087 java -jar target/review-room-0.1.0.jar
```

打开 [演示工作台](http://127.0.0.1:18087/)。页面应显示「演示模式」。如果运行环境限制本地 TCP 监听，可在同一打包产物上附加 `--spring.main.web-application-type=none --review.worker.enabled=false` 验证应用启动与数据库初始化。

## 项目与消息 API

项目房间的 API 路径使用 `/api/projects/{projectId}/rooms/{roomId}`。旧 `/api/rooms` 路由仍用于默认项目，旧发送接口保留原有 `202` 响应。

| 方法与路径 | 成功状态及返回值 |
| --- | --- |
| `POST /api/projects` | `201`，创建项目。请求体为 `{"name":"活动报名","constraints":"仅允许站内确认"}`，其中 `constraints` 可省略，最多 3000 字。 |
| `GET /api/projects` | `200`，返回项目列表。 |
| `POST /api/projects/{projectId}/rooms` | `201`，创建房间。请求体为 `{"title":"候补机制"}`，返回房间。 |
| `GET /api/projects/{projectId}/rooms` | `200`，返回指定项目下的房间列表。 |
| `GET /api/projects/{projectId}/rooms/{roomId}` | `200`，返回 `{room,messages}` 完整快照。 |
| `POST /api/projects/{projectId}/rooms/{roomId}/messages` | `201`，写入并返回消息。相同请求重试返回 `200` 和原消息。 |
| `GET /api/projects/{projectId}/rooms/{roomId}/messages` | `200`，按 `seq` 升序返回消息数组。 |
| `GET /api/projects/{projectId}/rooms/{roomId}/events` | `200`，返回 `text/event-stream`。 |
| `POST /api/projects/{projectId}/rooms/{roomId}/pause` | `204`，暂停当前回合。 |
| `POST /api/projects/{projectId}/rooms/{roomId}/decision` | `202`，请求生成旧版文本摘要。 |

| 错误状态 | 响应与原因 |
| --- | --- |
| `400` | JSON 或字段无效。缺少客户端 UUID 时返回 `REQUEST_ID_REQUIRED`。`replyToSeq` 是可选的正整数，引用在当前房间不存在时返回 `INVALID_REPLY_TO_SEQ`。 |
| `404` | 项目不存在时，房间列表和创建接口返回 `PROJECT_NOT_FOUND`。房间不存在或不属于路径中的项目时，房间接口返回 `ROOM_NOT_FOUND`。 |
| `409` | `REQUEST_ID_CONFLICT`。同一房间内已使用该 `requestId`，且本次正文或 `replyToSeq` 有变化。 |

业务错误使用 `application/problem+json`，包含 `status`、`detail`，表中列出的业务错误另带 `code`。客户端在首次发送前生成 UUID，遇到超时或连接丢失时使用原 ID、原正文和原引用重试。消息响应包含 `seq`、`author`、`body`、`sentAt`、`requestId` 和 `replyToSeq`。引用序号在房间内解释，各房间可以独立使用相同的序号和请求 ID。

SSE 的事件名为 `snapshot`，`id` 对应房间 `revision`，数据结构与读取房间接口一致。消息和回合状态随事务提交后一起可见。每次连接都会先返回当前完整快照，即使客户端带了 `Last-Event-ID`。前端以最新快照替换房间视图，断线期间已提交的消息会出现在重连快照中。

关闭演示 Worker 后可以只验收消息层。

```bash
ROOM_WORKER_ENABLED=false ROOM_MODEL_KEY= mvn spring-boot:run
```

```bash
api=http://127.0.0.1:8080/api
curl -fsS "$api/projects" -H 'Content-Type: application/json' --data '{"name":"活动报名"}'
project_id='<从项目响应复制 id>'
curl -fsS "$api/projects/$project_id/rooms" -H 'Content-Type: application/json' --data '{"title":"候补机制"}'
room_id='<从房间响应复制 id>'
room="$api/projects/$project_id/rooms/$room_id"

request_id=$(uuidgen)
message=$(printf '{"requestId":"%s","body":"第一条需求"}' "$request_id")
curl -i "$room/messages" -H 'Content-Type: application/json' --data "$message" # 201
curl -i "$room/messages" -H 'Content-Type: application/json' --data "$message" # 200，返回同一 seq
curl -fsS "$room/messages" -H 'Content-Type: application/json' \
  --data "$(printf '{"requestId":"%s","body":"补充：只做站内确认","replyToSeq":1}' "$(uuidgen)")"
curl -fsS "$room/messages"
curl -NsS "$room/events" # 按 Ctrl+C 断开，再运行同一命令读取最新快照
```

`mvn -o -B clean test` 在关闭 Worker 的测试配置下验证跨项目拒绝访问、12 个并发重发、序号顺序、SSE 重连及文件库迁移与重启。SSE 自动化使用 MockMvc 验证，结果与 MySQL 实例验收状态见[首版验收记录](docs/acceptance-v1.md)。

## 体验一场评审

### 浏览器操作

1. 创建项目「活动报名」和评审室「候补机制」。键入 `@`，用方向键选「产品」，按 Enter 确认点名。输入「活动满员后开放候补，有人取消后如何递补？」再按 Enter 发送。等产品提出排队规则、后端 @测试、测试回复确认与过期的并发边界。
2. 发送「@产品 请再梳理一次候补规则」，看到回合进行时立刻补充「首版只做站内确认」。后续角色回复应使用这条约束。也可用「暂停讨论」结束当前批次。
3. 讨论结束后点「生成草稿」。核对决策及验收项的消息出处，修改决定为「取消后按队列递补，候补人在有效期内主动确认；首版只做站内确认。」勾选「确认此决定」及验收项的「创建待办」，然后点「确认所选」。
4. 刷新或重启服务，在同一项目新开个人对话，问「候补这版怎么做，还有什么没测？」点击「来源 #序号」查看原消息。在项目记录中完成待办，再新开对话提问。创建第二个项目并重复提问，核对第二个项目的缺口提示。
5. 刷新或临时断网后恢复，核对房间和消息序号。发送失败时点「重试发送」复用原请求 ID。窄屏通过顶部「项目」「记录」打开两侧栏。

### HTTP API 操作

以下命令使用项目内置的「活动候补」样例。需要 `uuidgen` 生成消息请求 ID，用于避免重试时重复写入。

```bash
api=http://127.0.0.1:8080/api

# 1. 创建评审室，从返回的 JSON 中复制 id
curl -fsS "$api/rooms" -H 'Content-Type: application/json' \
  --data '{"title":"活动候补机制"}'
room_id='<房间 id>'

# 2. 发送需求，交给产品 Agent 开场
curl -fsS "$api/rooms/$room_id/messages" -H 'Content-Type: application/json' \
  --data "$(printf '{"body":"活动满员时支持候补，取消后怎么递补？","requestId":"%s"}' "$(uuidgen)")"

# 3. 订阅消息快照，观察三个角色接力；按 Ctrl+C 退出订阅
curl -NsS "$api/rooms/$room_id/events"

# 4. 发出新约束，点名让后端回应
curl -fsS "$api/rooms/$room_id/messages" -H 'Content-Type: application/json' \
  --data "$(printf '{"body":"@后端 只做站内确认，确认和过期同时发生怎么办？","requestId":"%s"}' "$(uuidgen)")"
```

重新订阅，等房间状态回到 `WAITING` 后退出订阅，生成评审草稿。

```bash
curl -fsS -X POST "$api/projects/default/rooms/$room_id/drafts"
```

响应包含原始草稿和可编辑条目。可按下方接口编辑、确认并查询项目记录。需要打断进行中的讨论时，调用 `POST /api/rooms/{id}/pause`。

## 评审记录 API

以下路径以 `/api/projects/{projectId}` 为前缀。旧版 `/decision` 仍提供文本摘要，结构化记录使用 `/drafts`。项目范围由 URL 内的项目、房间和记录归属共同校验，沿用首版本地单用户访问模型。

| 方法与相对路径 | 成功响应 |
| --- | --- |
| `POST /rooms/{roomId}/drafts` | `201`，生成草稿，无请求体。 |
| `GET /rooms/{roomId}/drafts` | `200`，返回房间草稿历史。 |
| `GET /rooms/{roomId}/drafts/{draftId}` | `200`，返回草稿详情。 |
| `PUT /rooms/{roomId}/drafts/{draftId}` | `200`，使用 `{editVersion, items}` 保存完整编辑稿。 |
| `POST /rooms/{roomId}/drafts/{draftId}/confirm` | `200`，使用 `{editVersion}` 确认已保存的选择，同版本重复确认返回原结果。 |
| `GET /review-records` | `200`，返回项目决定、待定问题及待办。加 `?includeSuperseded=true` 查看被取代决定。 |
| `POST /review-records/{recordId}/supersede` | `200`，使用 `{replacementId}` 指定同项目后来确认的有效决定，返回带 `supersededBy` 的旧记录。 |
| `POST /review-records/{recordId}/complete` | `200`，无请求体，将验收待办标记为 `DONE`。 |

草稿响应包含 `originalItems`、`items`、`transcriptVersion`、`editVersion` 和 `status`（`DRAFT` 或 `CONFIRMED`）。生成快照包含最近 24 条业务消息。其最后一条消息的 `seq` 是 `transcriptVersion`。用户和 Agent 新消息推进该版本，暂停、系统提示和旧版摘要均保留该版本。来源可通过 `roomId` 与 `seq` 跳回原消息，编辑时可引用同一快照内较早的业务消息。每个草稿保存 1–24 个条目，每个条目的正文最多 400 字，并附 1–8 条不同的来源。

`DECISION` 和 `ACCEPTANCE` 默认未选中。只有 `selected: true` 的条目会在确认后分别成为 `ACTIVE` 决定和 `OPEN` 待办。`QUESTION` 始终以 `PENDING` 写入项目记录。记录返回 `draftId`、`itemIndex`、最终正文、来源和状态。确认草稿后，原稿和最终编辑可在草稿历史中核对。

以下示例把一个来自消息 1 的建议改为「仅站内确认」。多条草稿时请保留其它需要的条目，因为 `PUT` 保存的是完整条目列表。

```bash
project="$api/projects/default"
drafts="$project/rooms/$room_id/drafts"
curl -fsS -X POST "$drafts"
draft_id='<从响应复制 id>'
curl -fsS -X PUT "$drafts/$draft_id" -H 'Content-Type: application/json' \
  --data "$(printf '{"editVersion":0,"items":[{"kind":"DECISION","text":"仅站内确认","selected":true,"sources":[{"roomId":"%s","seq":1}]}]}' "$room_id")"
# 使用 PUT 响应中的 editVersion
curl -fsS "$drafts/$draft_id/confirm" -H 'Content-Type: application/json' --data '{"editVersion":1}'
curl -fsS "$project/review-records?includeSuperseded=true"
```

| 状态 | 常见错误码及处理 |
| --- | --- |
| `400` | `INVALID_DRAFT_SOURCE` 引用无效，`INVALID_DRAFT_ITEMS` 条目无效，`EDIT_VERSION_REQUIRED` 缺少版本，`INVALID_REPLACEMENT` 缺少替代决定或指向自身。 |
| `404` | `PROJECT_NOT_FOUND`、`ROOM_NOT_FOUND`、`DRAFT_NOT_FOUND`、`REVIEW_RECORD_NOT_FOUND`，检查资源是否属于当前项目和房间。 |
| `409` | `EMPTY_DISCUSSION` 需先发言，`DRAFT_STALE` 需重新生成并复核，`DRAFT_EDIT_CONFLICT` 需刷新并复核，`DRAFT_CONFIRMED` 表示编辑对象已确认，`INVALID_REPLACEMENT` 或 `NOT_A_TODO` 表示记录当前不支持该操作。 |
| `502` / `503` / `504` | `INVALID_MODEL_DRAFT`、`MODEL_ERROR`、`MODEL_BUSY`、`MODEL_INTERRUPTED`、`MODEL_TIMEOUT`，可重新请求生成。 |

模型配置沿用 `ROOM_MODEL_*`。演示模式使用固定规则生成条目，真实模式要求模型返回 `{"items":[{"kind":"DECISION","text":"候选方案","sourceSeqs":[1]}]}`。服务端校验每个来源并设置初始选择状态。模型生成期间房间可继续讨论。如果有新业务消息，确认旧快照时返回冲突。

## 个人助理 API

以下路径以 `/api/projects/{projectId}/assistant/conversations` 为前缀。

| 方法与路径 | 功能 |
| --- | --- |
| `POST` | 创建空白对话，无请求正文，返回 `201` 和会话 `id`。 |
| `GET` | 列出当前项目的个人对话。 |
| `GET /{id}` | 读取会话目标与按 `seq` 排序的问答历史。 |
| `PUT /{id}/goal` | 用 `{"goal":"复核候补取消规则"}` 设置评审目标，传 `null` 清空。 |
| `POST /{id}/turns` | 提交 `{"question":"候补这版怎么做，还有什么没测？","requestId":"<客户端生成的 UUID>"}`，返回本轮问答。 |
| `POST /{id}/rooms` | 使用当前目标创建评审室并发出首条群消息，返回 `201`、房间、开场消息和所选背景。 |

每轮新提问读取项目当前的有效决定、待定问题和最新待办状态。回复提供 `answer.text` 和四组结构化记录 `decisions`、`pendingQuestions`、`openTodos`、`completedTodos`。每条记录的 `sources` 返回原群消息正文及 `href`，可直接 `GET /api/projects/{projectId}/rooms/{roomId}/messages/{seq}` 核对。`gaps` 提示缺少有效决定或来源无法验证。历史回复保留回答时的记录状态。重试同一个 `requestId` 返回原本的问答，改正文会得到 `409 REQUEST_ID_CONFLICT`。查看最新状态时应提交新的 `requestId`。

创建评审室时提交 `{"title":"候补取消评审","backgroundRecordIds":["<同项目记录 ID>"],"includeProjectConstraints":true}`。`backgroundRecordIds` 可以留空，`includeProjectConstraints` 省略时不会写入开场消息。创建与首条消息在同一事务提交，随后进入现有讨论流程。无目标返回 `409 ASSISTANT_GOAL_REQUIRED`。背景包含已被取代、来源无效或跨项目的记录时返回 `409 REVIEW_BACKGROUND_UNAVAILABLE`。跨项目读取会话或来源返回 `404`。

演示模式和真实模式均使用数据库查询和固定格式生成助理回复，模式切换影响评审室中的模型调用。可用 `mvn -o -B -Dtest=AssistantApiTest,DatabaseRestartTest test` 复测跨会话查询、开场与重启。

## 运行机制

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as 房间 API
    participant D as 数据库
    participant W as 回合调度器
    participant M as 角色模型
    U->>A: 发消息或点名
    A->>D: 追加消息并推进房间版本
    W->>D: 读取待处理回合与群聊上下文
    W->>M: 请求当前角色作答
    M-->>W: 回复与下一角色建议
    W->>D: 校验版本后写入回复
    U->>A: 订阅 SSE
    A-->>U: 推送最新房间快照
```

每条新用户消息先提交到数据库，并开始一个最多四次 Agent 发言的批次。首位 Agent 优先取正文中第一个有效点名。无点名时，根据正文及用户引用内容依次匹配测试、后端主题，其余由产品接话。点名支持 `@产品`、`@后端`、`@测试` 和英文角色标识，角色名后用空格或标点分隔。

后续先检查轮数上限，再取 Agent 正文中第一个有效的非本人点名，然后检查模型的停止建议和候选角色。未知点名会被跳过。候选角色未知、只点名本人且没有其他有效候选，或没有续聊建议时，批次停止。消息历史和 SSE 快照同步暴露以下字段。

| 字段 | 含义 |
| --- | --- |
| `messages[].author` | 发言者，三个角色分别为 `PRODUCT`、`BACKEND`、`QA`。 |
| `messages[].replyToSeq` | 被直接回应的房间内消息序号，可为空。 |
| `messages[].selectionReason` / `selectionSourceSeq` | 本次发言的选人依据及触发消息序号，例如 `MENTION` 及后端那条点名消息的序号。 |
| `room.turnReason` | 当前安排或停止依据，例如 `CONTEXT_QA`、`MODEL_CANDIDATE`、`MODEL_STOP`、`ROUND_LIMIT`、`PAUSED` 或 `MODEL_TIMEOUT`。 |

模型在固定容量后台线程池中运行。新消息和暂停都使原批次失效。提交前在房间行锁内同时比对版本和修订号，迟到或重复的完成结果无法追加消息。超时和非法响应会记录 `SYSTEM` 消息与 `FAILED` 状态，重新发消息即可启动新批次。项目约束来自建项目时传入的 `constraints`，当前讨论的新条件直接发到群聊。

### 模块 03 模型协议与验证

真实适配器向配置的 Chat Completions 地址发送 `model` 和 `messages`，从响应的 `choices[0].message.content` 读取 JSON 正文。例如：

```json
{"body":"我会验证确认和过期同时发生时只有一个操作成功。","replyToSeq":2,"nextRole":null,"stop":true}
```

`body` 必填。回复目标可省略或设为 `null`，有值时必须指向当前房间的已提交消息。候选角色可省略或设为 `null`。停止建议省略时按 `false` 处理。模型建议经过服务端路由规则。

```bash
mvn -o -B clean test
mvn -o -B -Dtest=DiscussionTest test
```

用候补房间发出「@后端 最后一个名额怎么分配？」可复现后端接话、点名测试、测试引用后端问题后停止。自动化测试覆盖新条件写入后旧结果丢弃、暂停、超时、非法引用、非法协议响应、重复完成和轮数上限。协议用进程内伪服务核对请求和解析。允许监听回环端口时，同一套断言也通过真实 HTTP 传输运行。真实供应商的调用与回复质量需要可用凭据和网络实测。

## 测试与验收

```bash
mvn -o -B clean verify
mvn -o -B -Dtest=FirstReleaseAcceptanceTest test
node scripts/check-workbench.cjs
```

首次下载依赖时去掉 `-o`。完整命令编译、执行 Surefire 及打包可运行 JAR。首版验收套件从临时文件型 H2 开始，通过 MockMvc 调用真实控制器、后台调度器和数据库，覆盖候补评审、插话、草稿确认、重复确认后的数据库行数、应用重启、待办更新、跨项目、SSE 续接和超时恢复。Node 检查用模拟事件验证前端状态切换。所有用例和证据见[首版验收记录](docs/acceptance-v1.md)，现场演示词见[三分钟演示稿](docs/demo-script.md)。

### 已知边界

- 首版面向本机单用户演示。API 按项目 ID 限制关联查询，当前没有账号鉴权。
- SSE 重连返回当前完整快照。回放单条事件和浏览器端历史分段加载未纳入首版。
- 演示模型使用固定回复。个人助理基于已确认项目记录进行检索和模板回答。真实模型质量、实际供应商连通性、MySQL 事务及完整浏览器交互均有单独的验收状态。
- 「候补」是评审示例。DevRoom 保存的是决策与测试待办，候补业务本身由使用者在自己的项目中实现。

模块需求见 [DevRoom 开发与验收手册](DevRoom-Prompts.md)。

## 文档参考

README 的导航、快速启动和协作示例参考了 [Dify](https://github.com/langgenius/dify)、[AutoGen](https://github.com/microsoft/autogen) 和 [CrewAI](https://github.com/crewAIInc/crewAI) 的文档组织方式。
