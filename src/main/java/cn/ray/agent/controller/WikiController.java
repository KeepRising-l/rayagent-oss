package cn.ray.agent.controller;

import cn.ray.agent.common.AuthInterceptor;
import cn.ray.agent.common.Result;
import cn.ray.agent.entity.KnowledgeGapEntity;
import cn.ray.agent.entity.WikiPageEntity;
import cn.ray.agent.entity.WikiRevisionEntity;
import cn.ray.agent.service.wiki.WikiService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 自进化 Wiki、顽固盲区榜、修订审阅/一键回滚与知识缺口接口。
 */
@RestController
@RequestMapping("/api/wiki")
@RequiredArgsConstructor
public class WikiController {

    private final WikiService wikiService;

    @GetMapping("/pages")
    public Result<List<WikiPageEntity>> listPages(@RequestParam(required = false) String domain,
                                                  @RequestParam(required = false) String keyword,
                                                  @RequestParam(defaultValue = "ask_count") String sortBy,
                                                  @RequestParam(defaultValue = "50") int limit,
                                                  HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(wikiService.listPages(userId, domain, keyword, sortBy, limit));
    }

    @GetMapping("/pages/{id}")
    public Result<WikiPageEntity> getPage(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(wikiService.requirePage(userId, id));
    }

    @PatchMapping("/pages/{id}")
    public Result<WikiPageEntity> patchPage(@PathVariable Long id,
                                            @RequestBody PatchPageRequest req,
                                            HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(wikiService.patchPage(userId, id,
                req == null ? null : req.getTitle(),
                req == null ? null : req.getDomain(),
                req == null ? null : req.getContentMd(),
                req == null ? null : req.getMasteryStatus()));
    }

    @DeleteMapping("/pages/{id}")
    public Result<Boolean> deletePage(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        wikiService.deletePage(userId, id);
        return Result.success(true);
    }

    @GetMapping("/revisions")
    public Result<List<WikiRevisionEntity>> listRevisions(@RequestParam(required = false) Long pageId,
                                                          @RequestParam(defaultValue = "ALL") String status,
                                                          @RequestParam(defaultValue = "30") int limit,
                                                          HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(wikiService.listRevisions(userId, pageId, status, limit));
    }

    @PostMapping("/revisions/{id}/apply")
    public Result<WikiPageEntity> applyRevision(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(wikiService.applyRevision(userId, id));
    }

    @PostMapping("/revisions/{id}/rollback")
    public Result<Map<String, Object>> rollbackRevision(@PathVariable Long id, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        WikiPageEntity restored = wikiService.rollbackRevision(userId, id);
        return Result.success(Map.of(
                "rolledBack", true,
                "restoredPage", restored == null ? Map.of() : restored
        ));
    }

    @GetMapping("/gaps")
    public Result<List<KnowledgeGapEntity>> listGaps(@RequestParam(defaultValue = "OPEN") String status,
                                                     @RequestParam(defaultValue = "50") int limit,
                                                     HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(wikiService.listGaps(userId, status, limit));
    }

    @PostMapping("/gaps")
    public Result<KnowledgeGapEntity> createGap(@RequestBody CreateGapRequest req, HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(wikiService.recordGapQuietly(
                userId, req.getSessionId(), req.getQuestion(), req.getSelectedText(),
                req.getTriggerReason() == null ? "USER_CORRECTION" : req.getTriggerReason()));
    }

    @PostMapping("/gaps/{id}/resolve")
    public Result<WikiService.UpsertOutcome> resolveGap(@PathVariable Long id,
                                                        @RequestBody ResolveGapRequest req,
                                                        HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(wikiService.resolveGapWithFeedback(
                userId, id, req.getUserFeedback(), req.getTargetPageId(), req.getNewPageTitle()));
    }

    @PostMapping("/lint")
    public Result<WikiService.LintReport> lint(HttpServletRequest http) {
        long userId = AuthInterceptor.currentUserId(http);
        return Result.success(wikiService.runRuleBasedLint(userId));
    }

    @Data
    public static class PatchPageRequest {
        private String title;
        private String domain;
        private String contentMd;
        private String masteryStatus;
    }

    @Data
    public static class CreateGapRequest {
        private Long sessionId;
        private String question;
        private String selectedText;
        private String triggerReason;
    }

    @Data
    public static class ResolveGapRequest {
        private String userFeedback;
        private Long targetPageId;
        private String newPageTitle;
    }
}
