<div align="center">

# DevRoom

**给独立开发者的多 Agent 方案评审室**

把一个还没想透的功能发进群，让产品、后端和测试 Agent 接着讨论。你可以随时补充约束、点名追问，最后生成一份评审草稿。

![Java 21](https://img.shields.io/badge/Java-21-0B1220?style=flat-square)
![Spring Boot 3.5](https://img.shields.io/badge/Spring_Boot-3.5-234436?style=flat-square)
![REST and SSE](https://img.shields.io/badge/REST_%2B_SSE-live-075985?style=flat-square)
![Development status](https://img.shields.io/badge/状态-后端原型-312E81?style=flat-square)

[快速启动](#快速启动) · [体验一场评审](#体验一场评审) · [运行机制](#运行机制) · [路线图](#路线图)

</div>

## 一个具体场景

你准备给活动报名加候补队列。产品 Agent 先追问候补人要不要手动确认，后端 Agent 接着分析最后一个名额如何分配，测试 Agent 把「确认提交与过期任务同时发生」变成验收用例。讨论途中，你可以补上一句「只做站内确认」，或直接 `@后端` 追问。评审结束时，草稿汇总候选方案、待确认问题和验收项。

![DevRoom 评审室界面原型，左侧为评审列表，中间为讨论区，右侧为成员与评审记录](docs/assets/review-room-prototype.jpg)

*界面设计原型。当前版本通过 HTTP API 体验，Web 界面在路线图中。*

## 当前可用能力

| 能力 | 当前实现 |
| --- | --- |
| 房间和群聊 | 创建评审室、查看历史。用户和三个角色共用一条按序保存的消息流。 |
| 点名和插话 | 识别 `@产品`、`@后端`、`@测试`；用户提交新消息或暂停后，上一轮迟到的模型响应会被丢弃。 |
| 实时更新 | SSE 推送带版本的房间快照，可用同一接口重新订阅当前状态。 |
| 评审草稿 | 按需从近期讨论生成草稿，写回房间和消息流。人工确认、独立待办与跨会话复用在路线图中。 |
| 两种模型模式 | 默认使用内置演示样例。配置服务端密钥后，可请求兼容 OpenAI Chat Completions 的模型。 |

## 快速启动

需要 **JDK 21**、**Maven** 和 `curl`。首次运行需要 Maven 下载依赖。应用默认监听本机 `127.0.0.1:8080`，H2 数据写入项目目录下的 `data/`。

```bash
git clone https://github.com/SMW-Aya/DevRoom-Agent.git
cd DevRoom-Agent
ROOM_MODEL_KEY= mvn spring-boot:run
```

打开另一个终端，确认服务处于演示模式。

```bash
curl -fsS http://127.0.0.1:8080/api/settings
# {"demo":true}
```

<details>
<summary>可选配置与真实模型接入</summary>

| 环境变量 | 用途 | 默认值 |
| --- | --- | --- |
| `ROOM_PORT` | HTTP 端口 | `8080` |
| `ROOM_DB_URL` | JDBC 连接地址 | `jdbc:h2:file:./data/review-room` |
| `ROOM_DB_USER` / `ROOM_DB_PASSWORD` | 数据库凭据 | `sa` / 空 |
| `ROOM_MODEL_URL` | 完整的 Chat Completions 地址 | `https://api.openai.com/v1/chat/completions` |
| `ROOM_MODEL_NAME` | 模型标识 | `gpt-4o-mini` |
| `ROOM_MODEL_KEY` | 服务端模型密钥。留空时启用演示模式 | 空 |

配置环境变量后重新启动服务，并通过 `/api/settings` 检查模式。真实模式会向配置的模型端点发送房间标题和最近的群聊消息。当前验证使用 H2 演示模式。真实模型调用和 MySQL 运行仍待验证。

</details>

## 体验一场评审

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
curl -fsS -X POST "$api/rooms/$room_id/decision"
curl -NsS "$api/rooms/$room_id/events"
```

看到 `RECORD` 消息即生成成功，也可用 `GET /api/rooms/{id}` 随时查看历史及当前草稿。需要打断进行中的讨论时，调用 `POST /api/rooms/{id}/pause`。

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

- **编排** — 服务读取角色点名及模型建议，决定下一位发言者。每条用户消息触发的单轮讨论最多包含四次 Agent 回复。
- **一致性** — 消息序号在房间事务内分配，用户消息按房间和 `requestId` 去重。模型调用在数据库事务外完成，回写前检查房间版本，避免用户插话后旧回复覆盖新上下文。
- **降级** — 模型超时或返回错误时，保留已提交的历史并记录失败状态。用户可以重新发消息继续。

## 路线图

- [x] 房间、群消息、角色接力、演示模型、SSE 快照、评审草稿
- [ ] 项目空间与个人助理入口
- [ ] 草稿编辑与人工确认、待办状态及来源追溯
- [ ] 跨会话读取已确认决定与最新待办
- [ ] Web 工作台、MySQL 验证与自动化回归用例

模块需求与验收步骤见 [DevRoom 开发与验收手册](DevRoom-Prompts.md)。

## 文档参考

README 的导航、快速启动和协作示例参考了 [Dify](https://github.com/langgenius/dify)、[AutoGen](https://github.com/microsoft/autogen) 和 [CrewAI](https://github.com/crewAIInc/crewAI) 的文档组织方式。
