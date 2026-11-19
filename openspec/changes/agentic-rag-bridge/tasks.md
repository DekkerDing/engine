## 1. 契约基座（engine 侧）

- [x] 1.1 在 `SearchRequest` DTO 补充可选 `tenantId` 字段（校验：非空白；缺省 `default`），并确保既有调用方零改动。验证：单测覆盖「缺省 → default」「显式值 → 透传至服务层」「空白 → 400」
- [x] 1.2 将 `tenantId` 从 `SearchController` 透传至 `SearchApplicationService` 检索链路，作为检索作用域语义的携带参数（暂不实现过滤，仅保留契约位）。验证：`/api/search` 带与不带 `tenantId` 均有稳定 200 响应

## 2. 检索健康探针（engine 侧）

- [x] 2.1 新增检索专用健康端点 `GET /api/search/health`：返回 HTTP 200 + 200 `{"ok": true}`，仅反映服务进程与检索主链路就绪，不带外部中间件状态。验证：单测/手动 curl 断言 200 与 ok=true
- [x] 2.2 端点纳入引擎既有行为边界（异常时 500/非 200 信封），并在 README 或接口文档记录契约字段，供 agent-memory 消费方对齐。验证：文档记录 + 端点行为与既有错误信封语义一致

## 3. engine 检索消费客户端（agent-memory 侧）

- [x] 3.1 在 `agent-memory` 仓库 `rag/` 包新增 `EngineRetriever`：复用 RestTemplate 调用 engine `POST /api/search`，超时/请求组装遵循 `OpenAiCompatClient` 既有范式，把响应项映射为 `KnowledgeFragment(docId, title, snippet, score, tokens)`。验证：mock server 单测断言请求体、超时参数、响应映射（含空结果/部分字段缺失两种边界）
- [x] 3.2 新增 engine 通道健康探针（对齐 `GatewayProbe`：连续 N 次失败才判不可达、单次成功立即恢复），暴露 `engineReachable()`。验证：单测覆盖「可达→true」「连续 N 次失败→false」「恢复→true」三态

## 4. 知识注入路由与降级（agent-memory 侧）

- [x] 4.1 `RetrievalAugmentationAdvisor` 持有的检索器抽象为可路由接口，支持 `agent.memory.rag.provider=engine|es`（缺省 `es`，兼容现状零迁移）。验证：默认 profile 行为与现状一致（仍是 ES 通道）
- [x] 4.2 provider=engine 时：engine 可达走 engine 通道；不可达自动回退 ES 知识库；两者均不可用时空注入不抛断主链路。注入片段保持既有 `<knowledge_base>` 标签与 `[KBx]` 溯源编号。验证：集成测试覆盖「engine 可达→走 engine」「engine 挂→回 ES」「全挂→对话正常返回且注入为空」三场景，且 Prompt 组装/引用提取链路无改动
- [x] 4.3 在 `application-*.yml` 增加 `agent.memory.rag.provider` 与 `engine.base-url` 配置项，并更新 `MemoryProperties` 绑定。验证：配置项可被正确绑定，切换 provider 后行为随之变化

## 5. 联合验收

- [x] 5.1 端到端：启动 engine（开启搜索服务）+ 启动 agent-memory（provider=engine），向 `/chat` 发一条在 engine 知识库中有命中的查询，断言回答包含标注的知识库引用（`[KBx]` 溯源）且 `injectedKbCount>0`。验证：真实进程联调通过
- [x] 5.2 降级联调：停掉 engine 进程，重复同一查询，断言对话仍正常返回且不抛异常；重启 engine，再次查询断言切回 engine 通道。验证：真实进程联调覆盖降级与恢复
- [ ] 5.3 run 两侧 lint/测试/构建（engine：`./gradlew test`；agent-memory：同款 gradle 命令），全绿后提交。验证：双端构建与测试通过