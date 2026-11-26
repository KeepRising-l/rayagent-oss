# Ray-Agent 项目介绍

## 项目概述

Ray-Agent 是一个基于 RAG（检索增强生成）技术的笔记智能问答系统。该项目采用六边形架构设计，实现了领域驱动设计（DDD）的核心思想。

## 技术架构

项目采用分层架构设计：

1. **Trigger 层**：负责 HTTP 请求的接收和响应
2. **Application 层**：编排业务用例，定义 Port 接口
3. **Domain 层**：核心业务逻辑，不依赖任何外部框架
4. **Infrastructure 层**：实现 Port 接口，对接外部服务

## 核心功能

- **知识库管理**：支持上传 PDF、Markdown 等格式的文档
- **智能问答**：基于 RAG 技术，从知识库中检索相关内容并生成答案
- **向量检索**：使用 PostgreSQL pgvector 进行高效向量相似度搜索
- **流式输出**：支持 SSE 流式返回，提供实时交互体验

## 技术栈

- **后端**：Java 17 + Spring Boot 3.3 + MyBatis-Plus
- **数据库**：PostgreSQL + pgvector
- **向量模型**：bge-m3
- **LLM**：小米 MiMo
- **文档解析**：Apache Tika