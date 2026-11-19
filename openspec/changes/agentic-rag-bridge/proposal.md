## Why

engine 已具备成熟的混合检索能力（语义+全文、RRF 融合、重排、text/image 双模态、缓存与降级），但它是**封闭的内部能力**：外部编排服务无法复用。本机已有独立进程 `agent-memory`（多轮记忆 + Agent 编排，浏览器端 Chat 入口），其知识注入目前只走自带的 ES 知识库。两套检索体系并存却互不相通——对话检索与记忆编排被割裂，形成重复建设。

## What Changes

- **开放 engine 检索为服务契约**：将现有 `POST /api/search` 的能力固化为可供 agent-memory 消费的稳定 RAG 数据源契约（请求/响应结构、模态透传、tenantId 作用域、降级语义），并新增基础健康探针端点供消费方探测可达性。
- **agent-memory 接入 engine 检索通道**：在其现有 `RetrievalAugmentationAdvisor` 的知识注入环节新增「engine 检索 Provider」，经 `agent.memory.rag.provider=engine` 切换启用；engine 不可达时回退 ES 知识库或空注入，不阻断对话主链路。
- **HTTP 桥接（独立进程 / 独立扩容）**：两服务通过 REST API 互调，不合并进程、不共享数据库，各保各的扩容与部署边界。engine 拒绝引入 PG/ES/Redis 等外部依赖的约束不受影响；agent-memory 保持其既有存储栈。
- **配置契约**：engine 侧无新增依赖（复用 spring-boot-starter-web 现有 HTTP 能力）；agent-memory 侧复用其已有 RestTemplate 客户端模式与降级链。

**不在本次范围**：NL2SQL（Q1，已决定忽略）；元数据过滤（Q3，按文档/分类/时间筛选，待 Q2 完成后评估）；多轮会话内工具调用循环、检索后推理。（Q2 语义见本机决策记录）

## Capabilities

### New Capabilities
- `agentic-rag-service`: engine 检索能力面向外部 Agent 编排服务（agent-memory）开放的服务契约能力——稳定的查询/响应契约、tenantId 作用域、模态透传、健康探针、降级语义。

### Modified Capabilities
<!-- 无 —— 本次不改动既有检索链路（text/image 混合检索、RRF、重排、缓存、降级）的 requirement 语义，仅在既有对外契约基础上加固与补充，故走新增能力。 -->

## Impact

- **代码（engine）**：`interfaces/rest/SearchController`（既有，契约固化/补充能力字段）；新增健康探针端点与配置；`application.yml` 新增桥接段配置（可选）。
- **代码（agent-memory，独立仓库）**：`rag/` 新增 engine 检索 Provider + 客户端 + 探针；`RetrievalAugmentationAdvisor` 增加 provider 路由；`MemoryProperties`/`application` profile 新增 `agent.memory.rag.provider=engine` 配置。
- **配置**：engine 可显式开启桥接契约（默认行为不变）；agent-memory 声明 provider 切换与 engine 基址。
- **依赖**：两侧均无新增第三方依赖。
- **行为边界**：engine 检索结果进 dialogue 的知识注入需保持既有 <knowledge_base> 标签与溯源编号语义；engine 不可达时 agent-memory 必须按既有降级哲学（连续 N 次失败才判不可达、单次成功立即恢复）回退，绝不抛断主链路。
- **系统**：两进程独立部署、独立扩容；跨仓库协作变更由各自 OpenSpec change 跟踪（本 change 含 engine 侧契约与 agent-memory 侧接入的联合验收标准）。