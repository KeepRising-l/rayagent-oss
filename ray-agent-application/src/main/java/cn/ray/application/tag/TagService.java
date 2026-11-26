package cn.ray.application.tag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 标签服务 - 作用域解析 + 别名合并（REQ-V2 F-47 / F-53）
 *
 * <p>规则：
 * <ul>
 *   <li>标签 = 用户自定义领域（自由文本），标题与标签分离；</li>
 *   <li>别名合并：多个标签名归入同一 group，作用域按「组」生效；</li>
 *   <li>作用域只收窄不扩大：scope=全库 → 不过滤；scope=某标签 → 文档 tag ∈ 同组标签集合。</li>
 * </ul>
 */
@Slf4j
@RequiredArgsConstructor
public class TagService {

    /** 「全库」哨兵值 */
    public static final String SCOPE_ALL = "ALL";

    private final TagAliasRepository tagAliasRepository;
    private final DocumentTagRepository documentTagRepository;

    /**
     * 解析会话作用域 → 允许的文档 tag 集合。
     *
     * @return null 表示全库（不过滤）；否则为同组标签名集合（含自身）
     */
    public Set<String> resolveScopeTags(Long userId, String scopeTag) {
        if (scopeTag == null || scopeTag.isBlank() || SCOPE_ALL.equalsIgnoreCase(scopeTag)) {
            return null; // 全库
        }
        String canonical = scopeTag.trim();
        Set<String> tags = new LinkedHashSet<>();
        tags.add(canonical);
        // 同 group 下所有别名都纳入作用域（F-53：作用域按组生效）
        tags.addAll(tagAliasRepository.findAliasesInSameGroup(userId, canonical));
        return tags;
    }

    /**
     * 文档打标签；tag 空则默认文件名（去扩展名）。
     */
    public String normalizeTag(String tag, String fileName) {
        if (tag != null && !tag.isBlank()) {
            return tag.trim();
        }
        if (fileName == null) {
            return "未命名";
        }
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        return base.isBlank() ? "未命名" : base.trim();
    }

    /**
     * 别名合并：把 names 全部归入 groupName 组（含 groupName 自身）。
     */
    public void mergeAliases(Long userId, String groupName, Collection<String> names) {
        if (groupName == null || groupName.isBlank()) {
            throw new IllegalArgumentException("组名不能为空");
        }
        String group = groupName.trim();
        Set<String> all = new LinkedHashSet<>();
        all.add(group);
        if (names != null) {
            names.stream().filter(n -> n != null && !n.isBlank()).map(String::trim).forEach(all::add);
        }
        for (String name : all) {
            tagAliasRepository.upsert(userId, group, name);
        }
        log.info("[Tag] 合并别名 userId={}, group={}, members={}", userId, group, all);
    }

    /**
     * 用户全部标签（文档上实际使用的 tag）+ 分组信息
     */
    public List<Map<String, Object>> listTags(Long userId) {
        // 一次查出全部别名映射，替代逐标签 findGroup 的 N+1 查询
        Map<String, String> groupMap = tagAliasRepository.findGroupMap(userId);
        return documentTagRepository.listUserTags(userId).stream()
                .map(tag -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("tag", tag);
                    m.put("group", groupMap.getOrDefault(tag, tag));
                    return m;
                })
                .toList();
    }

    /**
     * 查某 tag 的组内全部别名
     */
    public Set<String> aliasesOf(Long userId, String tag) {
        Set<String> s = new HashSet<>();
        s.add(tag);
        s.addAll(tagAliasRepository.findAliasesInSameGroup(userId, tag));
        return s;
    }
}
