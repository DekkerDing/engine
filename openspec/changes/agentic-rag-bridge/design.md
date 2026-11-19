## Context

动机与范围见 [proposal.md](./proposal.md)。技术现状：

- **engine 侧**：`POST /api/search` 已承载完整混合检索（`SearchController` → `SearchApplicationService.search(query, topK, modality, rerank, rerankCandidates)`），text/image 双路召回、RRF、重排、缓存、降级一次到位，响应为 `ApiResponse<SearchResult>` 信封。本 change 的增量不在检索本身，而在「契约可被外部编排服务稳定消费 + 可达性可探测」。
- **agent-memory 侧**（独立仓库 `F:\workspace\agent-memory`）：`MemoryOrchestrator` 十步链路中，知识注入由 `RetrievalAugmentationAdvisor`（`@Order(2)`）调用 `KnowledgeRetriever` 完成，当前实现为 ES `kb_document` 索引检索，输出 `KnowledgeFragment(docId, title, snippet, score, tokens)`。`ContextBundle.setKnowledge()` 是全链路既定注入点，`<knowledge_base>` 标签与 `[KBx]` 溯源编号由 `PromptAssembly` 统一编排——**新增 engine 通道不需要触碰下游**。
- **两侧技术栈同构**：JDK 8 + Spring Boot 2.x + RestTemplate。engine 已有成熟远程网关客户端模式（`GatewayProbe` 探针 + 降级），agent-memory 已有 `OpenAiCompatClient`（RestTemplate + 超时 + 请求组装的参考范式）。桥接零新增依赖。

## Goals / Non-Goals

**Goals:**
- 将 engine 检索能力固化为 agent-memory 可直接消费的稳定服务契约（请求/响应同构、tenantId 作用域、模态透传）。
- 提供轻量健康探针，让消费方以「连续 N 次失败判不可达、单次成功即恢复」的抖动松弛语义接入。
- agent-memory 在 `RetrievalAugmentationAdvisor` 层新增 engine Provider，可配置切换（`engine` / `es`），降级不中断对话主链路，知识注入格式与既有 `<knowledge_base>`/`[KBx]` 完全一致。
- 两进程独立部署、独立扩容，契约边界清晰。

**Non-Goals:**
- 不改造既有内部检索链路与响应格式（text/image、RRF、重排、缓存、降级全部原样）。
- 不做 NL2SQL（Q1，已忽略）、不做元数据过滤（Q3，待 Q2 完成后评估）。
- 不做多轮会话内工具调用循环、检索后推理、会话状态透传。
- 不引入共享存储、不合并进程、不要求 engine 依赖 PG/ES/Redis。
- 不做双向对称桥接的完整实现（engine 回调 agent-memory 的记忆检索仅在需要时评估，本 change 只保证「agent → engine 检索」主方向）。

## Decisions

### D1: 契约载体 = 既有 `POST /api/search`，不新建专用端点
**选择**：直接复用 `SearchController`，在其请求 DTO 上补充可选 `tenantId` 字段；响应保持 `ApiResponse<SearchResult>` 信封不变。
**理由**：检索能力已完整，新建 `/api/internal/search` 只是复制转发并无增量价值；tenantId 作为服务端作用域上限（缺省 `default`），与 agent-memory 的 tenant 语义对齐，不引入越权面。
**备选**：新建内部端点 + api-key 鉴权。→ 被否：本机局域网私有部署，鉴权徒增运维复杂度；若未来需要公网暴露，可加在网关卡而非应用层。

### D2: 健康探针端点独立于 `/api/system/health`
**选择**：在既有健康体系旁新增一个面向外部消费方的轻量端点（如 `GET /api/search/health`），仅反映服务进程 + 检索主链路就绪，返回 200 + `{"ok":true}`。
**理由**：`/api/system/health` 已聚合大量内部组件状态（探针、channels、degraded 语义），对消费方噪声过大且可能因外部中间件抖动产生误判；检索专用探针语义聚焦、稳定，与唯一事实源原则不冲突（每个端点回答自己的问题）。
**备选**：复用 `/api/system/health`。→ 部分采纳：消费方探针**优先**用检索专用端点，避免中间件状态波 TOCTOU。

### D3: agent-memory 侧用「可配置 Provider + 探针降级」，替换不删除 ES 通道
**选择**：`RetrievalAugmentationAdvisor` 持有的检索器抽象为可路由接口，`agent.memory.rag.provider=engine|es`（缺省 `es`，兼容现状零迁移）。engine 通道自带独立探针（对齐 `GatewayProbe` 的连续 N 失败/单次恢复语义）。
**理由**：ES 知识库是既有降级底线，直接替换会破坏降级链；路由式保留两通道，engine 不可达时自动回 ES，零代码干预。
**备选**：直接替换实现。→ 被否：丢失降级闭环，且 ES 索引可能仍被其他链路使用。

### D4: engine 客户端复用 agent-memory 现有 RestTemplate 模式，不引新依赖
**选择**：agent-memory 侧新增 `EngineRetriever`，用 RestTemplate 实现 `KnowledgeFragment` 产出（把 `/api/search` 响应项映射为 `KnowledgeFragment(docId, snippet→title, snippet, score, tokens)`），超时/重试遵循 `OpenAiCompatClient` 既有范式；探针状态机遵循 engine `GatewayProbe` 哲学。
**理由**：两侧同栈同款客户端，复制既有模式而非发明新抽象；KnowledgeFragment 字段天然对齐引擎返回，下游上下文组装零改动。
**备选**：引入 HTTP 客户端库 / OpenFeign。→ 被否：新增依赖与零外部依赖原则冲突。

## Risks / Trade-offs

- **[实践] agent-memory 侧改动在另一个仓库** → mitigation：本 change 的 delta spec 以 engine 契约为准绳，agent-memory 侧接入同样落在本 change 的验收标准里（联合验收）；agent-memory 主 spec 归档在其仓库自己的 change 中，双仓 change 以本 change 为事实源。
- **[可靠性] engine 检索链路本身的降级/重排/缓存语义被外部消费放大** → mitigation：探针端点只反映主链路就绪；消费方侧有独立探针与降级，engine 半健康也不会让对话断链。
- **[契约漂移] snippet/title 字段语义在未来检索增强后变化** → mitigation：契约在 spec 固化（docId/snippet/score），任何变更必须过 OpenSpec 主 spec 变更流程。
- **[绩效] 每个对话多一跳 HTTP** → mitigation：engine 侧 Caffeine 缓存已有命中路径；降级阈值与超时收敛到亚秒级，非对话热路径场景可接受。

## Migration Plan

1. **engine 侧**：补 `tenantId` 到 `SearchRequest`（可选字段、缺省 default），新增检索专用健康端点；默认行为完全不变——既有客户端零改动。
2. **agent-memory 侧**（独立仓库）：新增 `EngineRetriever` + 探针 + `provider` 配置；`RetrievalAugmentationAdvisor` 接入路由；配置 `agent.memory.rag.provider=engine` + `engine.base-url`。
3. **回滚**：改回 `provider=es` 即恢复现状；engine 侧新增字段与端点向后兼容，可随时摘除。

## Open Questions

- engine 侧健康探针对消费方暴露的鉴权/内网约束仅在有公网诉求时评估（现状：本机局域网，省略）。