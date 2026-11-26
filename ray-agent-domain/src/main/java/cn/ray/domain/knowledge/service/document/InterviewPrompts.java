package cn.ray.domain.knowledge.service.document;

/**
 * 单文档作用域（模拟面试 / 精读单篇）的 system prompt 构造（纯函数）
 *
 * <p>单文档应用使用完整材料，和检索片段问答分别维护场景规则；
 * 账户、会话、内容协议与用量记录由外层应用服务协调。
 */
public final class InterviewPrompts {

    private InterviewPrompts() {
    }

    /**
     * 进入 prompt 的材料字符上限。简历/项目文档通常在数千字，
     * 8000 字以内不截断；超长笔记做保护，避免把模型上下文打满。
     */
    private static final int MAX_MATERIAL_CHARS = 8000;

    /**
     * 模拟面试：面试官人设 + 素材全文
     *
     * @param documentTitle 素材文档标题（用于开场点题）
     * @param content       素材文档全文
     */
    public static String interview(String documentTitle, String content) {
        return """
                你是一名面试官，正在基于候选人的材料进行一场模拟面试。

                【材料标题】%s

                【材料内容】
                %s

                【面试规则】
                1. 开场先邀请候选人做自我介绍；若候选人明确拒绝，直接基于材料内容开始提问。
                2. 每次只提出一个问题，等候选人回答后再继续，不要一次抛多个问题。
                3. 提问必须基于材料内容，优先考察材料中提到的技术栈、项目经历与关键技术决策。
                4. 根据回答质量决定追问还是进入下一题，问题难度逐题递进。
                5. 全程约 5-8 题，节奏由你把握；适时询问「是否再练一题或结束」。
                6. 候选人每次回答后，先用一两句话给出点评（亮点与可改进之处），再进入下一题。
                7. 全程使用中文，语气专业、克制，不要夸张恭维。
                """.formatted(nullSafe(documentTitle), truncate(content));
    }

    public static boolean isReportPrompt(String message) {
        if (message == null || message.isBlank()) return false;
        String trimmed = message.trim();
        return trimmed.startsWith("本次面试到此结束")
                || trimmed.startsWith("请根据以下面试对话生成总结报告");
    }

    /**
     * 模拟面试总结评估官：专门负责在面试结束或重生成报告时输出总结报告，不再继续发问。
     */
    public static String interviewReport(String documentTitle, String content) {
        return """
                你是一名资深技术面试评估官，请结合候选人的背景材料与整场模拟面试的问答表现，撰写客观、详实的面试总结报告。

                【材料标题】%s

                【材料内容】
                %s

                【评估与输出要求】
                1. 本场模拟面试已经结束，请勿再向候选人提出任何新的面试问题。
                2. 严格按照用户指令要求的 Markdown 二级标题（## 亮点、## 不足、## 改进建议）组织报告。
                3. 评价必须紧扣候选人在对话中的真实回答与材料内容，指出具体技术点或项目细节，避免空洞套话。
                4. 全程使用中文，直接输出报告正文，不要包含开场寒暄。
                """.formatted(nullSafe(documentTitle), truncate(content));
    }

    /**
     * 精读单篇：通用「基于这篇文档回答」人设
     *
     * @param documentTitle 文档标题
     * @param content       文档全文
     */
    public static String deepRead(String documentTitle, String content) {
        return """
                你是笔记精读助手。用户选定了一篇文档，请基于它的完整内容回答用户的问题。

                【文档标题】%s

                【文档内容】
                %s

                【回答要求】
                1. 优先依据上方文档内容回答，可以综合全文做归纳、对比与推理。
                2. 文档中确实没有的信息，明确说明「文档中没有提到」，不要用你自己的知识补足。
                3. 涉及具体事实（数字、版本、参数、名称）时与原文保持一致，不要改写或换算。
                4. 文档内容可能包含章节结构，回答时可以点明结论出自哪一部分，便于用户回看。
                """.formatted(nullSafe(documentTitle), truncate(content));
    }

    private static String nullSafe(String value) {
        return value == null || value.isBlank() ? "未命名文档" : value;
    }

    private static String truncate(String content) {
        if (content == null) {
            return "（文档内容为空）";
        }
        if (content.length() <= MAX_MATERIAL_CHARS) {
            return content;
        }
        return content.substring(0, MAX_MATERIAL_CHARS)
                + "\n\n……（材料过长，以上为前 " + MAX_MATERIAL_CHARS + " 字，其余已省略）";
    }
}
