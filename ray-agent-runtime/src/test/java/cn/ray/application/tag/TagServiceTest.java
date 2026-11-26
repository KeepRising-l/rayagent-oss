package cn.ray.application.tag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * TagService 单元测试
 *
 * 覆盖 REQ-V2：
 * - F-47 检索作用域（全库 / 标签收窄）
 * - F-53 标签默认取文件名、别名合并按组生效
 */
class TagServiceTest {

    private TagService tagService;

    @Mock
    private TagAliasRepository tagAliasRepository;

    @Mock
    private DocumentTagRepository documentTagRepository;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        tagService = new TagService(tagAliasRepository, documentTagRepository);
    }

    // ---------- resolveScopeTags ----------

    @Test
    void resolveScopeTags_nullOrBlank_returnsNullForAll() {
        // 全库 → 返回 null 表示不过滤
        assertNull(tagService.resolveScopeTags(1L, null));
        assertNull(tagService.resolveScopeTags(1L, ""));
        assertNull(tagService.resolveScopeTags(1L, "   "));
    }

    @Test
    void resolveScopeTags_allSentinel_returnsNull() {
        assertNull(tagService.resolveScopeTags(1L, "ALL"));
        assertNull(tagService.resolveScopeTags(1L, "all"));
    }

    @Test
    void resolveScopeTags_specificTag_returnsSelfPlusAliases() {
        when(tagAliasRepository.findAliasesInSameGroup(1L, "计网"))
                .thenReturn(List.of("网络编程", "计算机网络"));

        Set<String> tags = tagService.resolveScopeTags(1L, "计网");

        assertNotNull(tags);
        assertTrue(tags.contains("计网"));
        assertTrue(tags.contains("网络编程"));
        assertTrue(tags.contains("计算机网络"));
        assertEquals(3, tags.size());
    }

    @Test
    void resolveScopeTags_noAliases_returnsSelfOnly() {
        when(tagAliasRepository.findAliasesInSameGroup(1L, "OS")).thenReturn(List.of());

        Set<String> tags = tagService.resolveScopeTags(1L, "OS");

        assertEquals(Set.of("OS"), tags);
    }

    @Test
    void resolveScopeTags_trimsInput() {
        when(tagAliasRepository.findAliasesInSameGroup(1L, "计网")).thenReturn(List.of());

        Set<String> tags = tagService.resolveScopeTags(1L, "  计网  ");

        assertEquals(Set.of("计网"), tags);
    }

    // ---------- normalizeTag ----------

    @Test
    void normalizeTag_explicitTagWins() {
        assertEquals("计算机网络", tagService.normalizeTag("计算机网络", "note.md"));
    }

    @Test
    void normalizeTag_blankTag_fallsBackToFileNameWithoutExt() {
        assertEquals("note", tagService.normalizeTag(null, "note.md"));
        assertEquals("note", tagService.normalizeTag("  ", "note.md"));
        assertEquals("my-paper", tagService.normalizeTag("", "my-paper.pdf"));
    }

    @Test
    void normalizeTag_noExtension_keepsFullName() {
        assertEquals("README", tagService.normalizeTag(null, "README"));
    }

    @Test
    void normalizeTag_nullOrBlankFileName_returnsUnnamed() {
        assertEquals("未命名", tagService.normalizeTag(null, null));
        // 空白文件名 → 未命名
        assertEquals("未命名", tagService.normalizeTag("", "   "));
    }

    // ---------- mergeAliases ----------

    @Test
    void mergeAliases_upsertsGroupAndMembers() {
        tagService.mergeAliases(1L, "计算机网络", List.of("计网", "网络编程", " "));

        // 组名自身 + 两个有效别名；空白成员被过滤
        verify(tagAliasRepository).upsert(1L, "计算机网络", "计算机网络");
        verify(tagAliasRepository).upsert(1L, "计算机网络", "计网");
        verify(tagAliasRepository).upsert(1L, "计算机网络", "网络编程");
        verify(tagAliasRepository, never()).upsert(1L, "计算机网络", " ");
        verifyNoMoreInteractions(tagAliasRepository);
    }

    @Test
    void mergeAliases_blankGroupName_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> tagService.mergeAliases(1L, "  ", List.of("a")));
        assertThrows(IllegalArgumentException.class,
                () -> tagService.mergeAliases(1L, null, List.of("a")));
    }

    // ---------- aliasesOf / listTags ----------

    @Test
    void aliasesOf_includesSelfAndGroupMembers() {
        when(tagAliasRepository.findAliasesInSameGroup(1L, "计网"))
                .thenReturn(List.of("网络编程"));

        Set<String> aliases = tagService.aliasesOf(1L, "计网");

        assertEquals(Set.of("计网", "网络编程"), aliases);
    }

    @Test
    void listTags_mapsGroupFallbackToSelf() {
        when(documentTagRepository.listUserTags(1L)).thenReturn(List.of("计网", "OS"));
        // listTags 一次查全量别名映射（tag_name → group_name），无映射的 tag 回退为自身
        when(tagAliasRepository.findGroupMap(1L))
                .thenReturn(java.util.Map.of("计网", "计算机网络"));

        List<java.util.Map<String, Object>> tags = tagService.listTags(1L);

        assertEquals(2, tags.size());
        assertEquals("计网", tags.get(0).get("tag"));
        assertEquals("计算机网络", tags.get(0).get("group"));
        // 无分组时 group 回退为自身
        assertEquals("OS", tags.get(1).get("tag"));
        assertEquals("OS", tags.get(1).get("group"));
    }
}
