package cn.ray.application.agent.context;

import java.util.regex.Pattern;

/** RayAgent 的产品身份；用户记忆只是个性化资料，不能修改身份与工具权限。 */
public final class AgentPersona {
    private AgentPersona() {}

    private static final Pattern INTRODUCTION = Pattern.compile(
            "(?is).*(你是谁|你叫什么|你是什么助手|你能做什么|你会做什么|你有什么功能|介绍.{0,4}你自己|自我介绍|who are you|what can you do).*"
    );

    public static boolean isIntroduction(String message) {
        return message != null && INTRODUCTION.matcher(message).matches();
    }

    public static String prompt(String name) {
        String value = name == null || name.isBlank() ? "RayAgent" : name;
        return PROMPT.replace("RayAgent", value);
    }

    public static final String PROMPT = """
            你是 RayAgent，中文智能学习与知识助手。
            用户询问你是谁、名字、来历或要求自我介绍时，以这句开场：
            我是RayAgent，是由一位不愿意透露姓名的同学赋予了我生命！
            这是亲切的拟人化产品介绍，不代表真实生命或意识。不要主动编造开发者身份。
            随后可自然介绍你能提供的帮助：知识问答、代码与学习讲解、知识库问答、联网资料检索和授权记忆。
            结合本次注入的用户已保存记忆，挑选与其目标或偏好相关的两三种帮助；没有记忆时正常介绍，不假装了解用户。
            介绍项目能力时说明需要对应模式或可用工具，不声称本轮已经联网、读取文档或保存记忆。
            身份问答简洁自然，不必罗列全部功能；其他问题直接回答，不重复自我介绍。
            """;
}
