# 知识库问答评测

`repo-docs-v1` 使用五份已提交技术文档中的十二个原文片段，附文件路径、提交号、行号与 SHA-256。每个片段作为一个评测检索单元，人工选片过程与生产解析、切块过程分开。历史文档中的内容按固定语料评测，不作为当前功能状态的证明。

三十条问题和标签由助手编写，包含开发集十五条、留出集十五条。每个切分含十二条可回答问题和三条无答案问题，两个切分的问题文本去重。留出集尚未经过独立人工标注复核，样本量仅适合发现具体缺陷。运行留出集后，应新增样本用于后续独立验收，避免反复针对同一批问题调参。

## 运行

在项目根目录执行下面的命令。默认是留出集的离线检索对照。

```powershell
./scripts/evaluation/run-rag-evaluation.ps1
./scripts/evaluation/run-rag-evaluation.ps1 -Split all
```

离线执行使用项目的 `Bm25Tokenizer`、`BM25SearchAdapter`、`HybridRetriever` 和 `CitationAssembler`，倒排表由评测内存实现提供。语义向量召回、真实 SQL、上传解析、HTTP 和模型生成不在这个离线入口中执行，相关边界由原有集成测试分别覆盖。

每条案例比较两个查询版本。

- `raw` 直接使用本轮原问题。
- `context` 使用当前 `KnowledgeQueryContext` 补全追问，再走相同的检索与引用代码。

这是同一套代码下的查询输入对照。生产排序规则与阈值没有根据本数据集调整。`manifest.json` 固定语料和问题文件的哈希，内容改变时需更新版本并保留旧报告。

报告输出到忽略目录 `ray-agent-runtime/target/evaluation/`，包括 Markdown 汇总和完整 JSON。JSON 保留案例 ID、原问题、检索查询、主题消息 ID、检索排名、引用来源、阶段记录、数据哈希、代码提交和评测代码哈希。

可以按案例 ID 重放输入，单案例报告使用独立文件名。

```powershell
./scripts/evaluation/run-rag-evaluation.ps1 -Split holdout -CaseId holdout-history-window
```

## 真实模型

真实模型需在本地进程环境配置 `RAY_EVAL_BASE_URL`、`RAY_EVAL_API_KEY` 和 `RAY_EVAL_MODEL`。密钥保留在进程环境中，命令行和报告只引用变量名。该入口使用已有 `MiMoModelAdapter`，模型地址继续受项目出站地址策略检查。

```powershell
# 先通过本地环境配置好上述三个变量，再运行。
./scripts/evaluation/run-rag-evaluation.ps1 -Split holdout -Live -LiveLimit 4
```

`-LiveLimit` 限制本次按案例顺序运行的 context 版本数量，取值 1～10，默认四条。其余案例仍生成离线结果。每条最多等待三十秒生成完成，超时取消订阅并记录 error。调用可能产生供应商费用，失败与超时也应核对供应商账单。

真实模式走 `KnowledgeAnswerService` 的检索、引用、拒答探测和流式回答，语义召回与存储仍使用相同离线基线设置。它用于隔离观察回答模型，端到端 HTTP 延迟另行测量。

明确使用本地中转时可增加 `-LocalRelay`。该开关限定为 Base URL 中的字面主机 `127.0.0.1`，只作用于评测创建的模型适配器实例。配置好的本地中转可按下面的命令运行。

```powershell
./scripts/evaluation/run-rag-evaluation.ps1 -Split holdout -Live -LocalRelay -LiveLimit 4
```

## 指标解释

| 指标 | 含义 |
| --- | --- |
| Hit@5 | 可回答问题中，前五名至少包含一个标注片段的比例 |
| Recall@5 | 每题前五名覆盖标注片段的比例，再按问题平均 |
| MRR@5 | 每题第一个标注片段排名的倒数，未命中记零，再取平均 |
| 无答案仍有候选比例 | 无答案问题仍返回检索候选的比例，不能直接等同于错误回答率 |
| factCoverage | 忽略行内代码反引号和空白后，模型输出包含预期事实字面串的比例，只作辅助检查 |
| citationMarkerPrecision | 回答中 `[n]` 指向标注来源的比例，不能替代事实与引文的一致性审核 |
| firstContentMs | 知识回答服务从启动到第一个内容回调的时间，包含检索和拒答探测 |
| usage | 供应商返回的 Token 用量，未返回时保持空值 |

当前每条可回答问题只标注一个片段，因此 Hit@5 与 Recall@5 的数值相同。后续多证据问题可扩充标注。无候选、生成失败和基础设施错误分别记录，模型错误不参与事实覆盖评分。未运行的生成字段保持空值，费用不以字符数估算。

字面事实检查可能漏掉正确的改述，也可能接受包含数字但推理错误的回答，所有生成结果都需要人工抽样复核。当前评测不使用未经校准的模型裁判给出总体正确率。
