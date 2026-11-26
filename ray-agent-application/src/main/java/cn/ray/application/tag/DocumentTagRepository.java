package cn.ray.application.tag;

import java.util.List;

/**
 * 文档标签读写仓储
 */
public interface DocumentTagRepository {

    /**
     * 用户库中出现过的全部标签
     */
    List<String> listUserTags(Long userId);
}
