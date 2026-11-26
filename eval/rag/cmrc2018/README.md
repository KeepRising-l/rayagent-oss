# CMRC 2018 公开中文问答子集消融评测（`cmrc2018-dev-subset-v1`）

本目录存放从公开中文机器阅读理解标准数据集 **CMRC 2018**（EMNLP 2019，`ymcui/cmrc2018` dev split，协议 `CC-BY-SA-4.0`）抽取并冻结的多段检索与重排评测子集，与仓库文档基线评测 `eval/rag/{corpus,cases,manifest}.json` 完全隔离、互不修改。

## 数据集规格

- **文档规模**：42 篇中文维基百科长条目
- **分块规模**：168 个按句边界切分的细粒度分块（平均每篇约 4 个同主题兄弟分块，构成天然同实体困难负样本）
- **问题规模**：150 道人工编写自然语言问题，按官方答案字符偏移量精确映射至唯一标注分块 `goldChunkIds`
- **完整性校验**：`manifest.json` 固定 `corpus.json` 与 `cases.json` 的 SHA-256 哈希，每次常规 `mvn test` 自动校验哈希与答案跨度对齐。

## 运行方式

### 1. 真实稠密向量消融模式（推荐：生成简历可核验真实指标）

先在当前终端环境变量设置有效硅基流动密钥（或在 `ray-agent-runtime/src/main/resources/application-local.yml` 配置有效 `embedding.api.key`，切勿提交密钥入库）：

```powershell
$env:SILICONFLOW_API_KEY = "sk-..."   # 或使用 $env:RAY_EVAL_EMBEDDING_KEY
./scripts/evaluation/run-cmrc2018-ablation.ps1 -Live
```

`-Live` 模式强制直连远端 `BAAI/bge-m3`（1024 维），若密钥缺失或返回 `401` 将直接报错失败，绝不静默降级为本地哈希向量；首次请求完成后向量自动缓存至忽略目录 `ray-agent-runtime/target/evaluation/cmrc2018-embeddings-cache.json`，重复消融 0 额外开销。

### 2. 离线烟雾回归模式（无远端密钥时验证评测全链路）

```powershell
./scripts/evaluation/run-cmrc2018-ablation.ps1
```

若远端向量服务未配置有效密钥，自动回退并在报告中显式标记 `local-char-ngram-hash-1024d (offline-smoke)`，用于离线验证 5 组消融管线：

1. `BM25-Only`（单路关键词检索）
2. `Dense-Vector-Only`（单路向量检索）
3. `Hybrid-RRF`（双路 RRF 融合，`k=60`）
4. `Hybrid + Legacy-Reranker`（修复前 `BM25 max=1.0` 强制归一失真对照）
5. `Hybrid + Calibrated-Reranker`（P0-2 饱和度/覆盖率校准 + 双路共识 + 中文双字短语精排最终方案）

报告输出至：`ray-agent-runtime/target/evaluation/cmrc2018-ablation.md` 与 `cmrc2018-ablation.json`。
