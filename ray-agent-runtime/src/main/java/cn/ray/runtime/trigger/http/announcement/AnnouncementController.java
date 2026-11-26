package cn.ray.runtime.trigger.http.announcement;

import cn.ray.application.announcement.service.AnnouncementService;
import cn.ray.runtime.trigger.http.common.auth.AuthAttributes;
import cn.ray.domain.types.result.Result;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 面向普通用户的公告接口（右上角铃铛）
 *
 * <p>发布 / 编辑公告仍走 {@code /api/admin/announcements}：铃铛里的「新增公告」
 * 只是管理端面板的轻量入口，没必要为它再开一套写接口。
 *
 * <p>userId 一律取令牌属性（{@link AuthAttributes#AUTH_USER_ID}），不接受客户端传入——
 * 已读记录是"谁看过"，信任 query/body 里的 userId 就能替别人标记已读。
 */
@RestController
@RequestMapping("/api/announcements")
@RequiredArgsConstructor
public class AnnouncementController {

    private final AnnouncementService announcementService;

    /** 已发布公告列表，带当前用户的已读标记 */
    @GetMapping
    public Result<List<Map<String, Object>>> list(HttpServletRequest request) {
        return Result.success(announcementService.listPublishedFor(currentUserId(request)));
    }

    /** 未读数：红点只依赖这个数字，不必把整份列表拉到前端 */
    @GetMapping("/unread-count")
    public Result<Map<String, Object>> unreadCount(HttpServletRequest request) {
        // 显式泛型：裸 Map.of("count", long) 推断成 Map<String,Long>，无法赋给 Map<String,Object>
        return Result.success(Map.<String, Object>of("count", announcementService.unreadCount(currentUserId(request))));
    }

    /** 标记已读（用户点击某条公告时调用） */
    @PostMapping("/{id}/view")
    public Result<Boolean> markViewed(@PathVariable Long id, HttpServletRequest request) {
        return announcementService.markViewed(currentUserId(request), id)
                ? Result.success(true)
                : Result.fail(404, "公告不存在或已下线");
    }

    /** 当关闭令牌校验（auth.token.required=false）时按统一规范回退默认本地调试账号 */
    private static Long currentUserId(HttpServletRequest request) {
        return AuthAttributes.currentUserId(request, null);
    }
}
