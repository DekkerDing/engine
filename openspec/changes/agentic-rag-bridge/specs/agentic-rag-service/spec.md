## Purpose

让 engine 的现有混合检索能力（语义+全文、RRF 融合、可重排、text/image 多模态）以稳定服务契约形式开放给外部 Agent 编排服务（agent-memory）消费，作为对话上下文的知识数据源，同时保持既有内部检索行为完全不变。

## ADDED Requirements

### Requirement: 检索服务对外开放契约
系统 SHALL 通过既有 `POST /api/search` 接口向外部编排服务提供 RAG 数据源检索。请求 SHALL 支持 `query`（必填、非空白）、`topK`、`modality`（`text`/`image`，缺省 `text`）、`rerank`、`rerankCandidates` 与 `tenantId`（作用域限定，缺省 `default`）。响应 SHALL 返回命中文档列表，每项含 docId、snippet 摘要与相关性 score，且 SHALL 保持 `{query, items, total, tookMs, degraded, cached, modality, reranked}` 信封结构，与既有内部检索返回完全同构，便于消费方直接注入对话上下文。

#### Scenario: 外部服务检索文本知识
- **WHEN** agent-memory 以 `{"query": "xxx", "topK": 10, "tenantId": "t1"}` 调用 `/api/search`
- **THEN** 返回 `code=0` 的信封，`data.items` 为按相关性降序的命中列表，每项含 docId/snippet/score，`modality=text`，`degraded/cached` 如实反映链路状态

#### Scenario: 跨模态检索
- **WHEN** 请求 `modality="image"`
- **THEN** 走既有图-文双路召回+重排路径，响应同构返回，`modality=image`

#### Scenario: 非法查询契约校验
- **WHEN** `query` 为空或纯空白、`topK` 超上限、`modality` 为未知值
- **THEN** 返回 400 信封错误（`code=1xxx`），与既有内部校验语义一致，不产生副作用

### Requirement: 检索可达性健康探针
系统 SHALL 暴露一个轻量健康端点，供消费方（agent-memory）周期探测 engine 检索服务是否可达。健康判定 SHALL 只反映服务进程与检索主链路可用性，不依赖任何外部中间件状态，保证探测结果稳定可信。

#### Scenario: 服务可用时探测为健康
- **WHEN** 消费方请求健康端点且 engine 服务正常
- **THEN** 返回 HTTP 200 且包含 `ok=true` 及检索主链路就绪标识

#### Scenario: 服务不可达时探测失败
- **WHEN** engine 进程未启动、网络不可达或健康端点返回非 200
- **THEN** 消费方可据此判定 engine 不可达并进入降级路径

### Requirement: 消费方降级与恢复语义
系统（两侧整体契约）SHALL 保证：engine 检索服务不可达时，agent-memory 侧按「连续 N 次探测失败才判定不可达、单次成功立即恢复」的抖动松弛语义降级，降级期间对话主链路必须继续（回退 ES 知识库或空注入，知识注入保持既有 `<knowledge_base>` 标签与溯源编号语义），绝不因检索桥异常而中断对话。

#### Scenario: engine 瞬时抖动不误伤对话
- **WHEN** 单次检索调用超时或失败但未达连续失败阈值
- **THEN** agent-memory 不判引擎不可达，继续尝试 engine 通道，对话应答不受影响

#### Scenario: engine 长时间不可达进入降级
- **WHEN** 连续 N 次探测/调用失败
- **THEN** agent-memory 切到降级知识源（ES 或空注入），对话正常返回，且随后 engine 恢复一次成功立即切回

#### Scenario: 降级期间对话仍带溯源语义
- **WHEN** 降级路径从 ES 知识库取知识
- **THEN** 注入的片段保持既有 `<knowledge_base>` 标签与 `[KBx]` 溯源编号，与 engine 通道注入的格式一致，下游 Prompt 组装与引用提取零改动

## MODIFIED Requirements

<!-- 无 —— 既有检索链路全部作为内部语义保持原样（见 proposal Modified Capabilities 说明）。 -->