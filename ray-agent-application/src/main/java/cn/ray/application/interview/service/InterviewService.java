package cn.ray.application.interview.service;

import cn.ray.application.interview.model.InterviewEntity;
import cn.ray.application.interview.port.InterviewRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 面试服务 - 发起 / 结束 / 报告留存
 *
 * <p>REQ-V2：提前结束也进入「已完成」；报告失败状态仍置已完成、可重新生成（F-45）。
 */
@Slf4j
@RequiredArgsConstructor
public class InterviewService {

    private final InterviewRepository interviewRepository;

    public InterviewEntity start(Long userId, Long sessionId, Long documentId, String documentTitle) {
        // 已有进行中的面试则阻止（F-36）——由调用方校验，这里直接建
        InterviewEntity e = InterviewEntity.builder()
                .userId(userId)
                .sessionId(sessionId)
                .documentId(documentId)
                .documentTitle(documentTitle)
                .status("IN_PROGRESS")
                .reportStatus("NONE")
                .build();
        InterviewEntity saved = interviewRepository.save(e);
        log.info("[Interview] started id={}, userId={}, doc={}", saved.getId(), userId, documentTitle);
        return saved;
    }

    public Optional<InterviewEntity> findInProgress(Long userId) {
        return interviewRepository.findInProgressByUserId(userId);
    }

    public Optional<InterviewEntity> get(Long id, Long userId) {
        return interviewRepository.findById(id).filter(i -> i.getUserId().equals(userId));
    }

    public List<InterviewEntity> list(Long userId) {
        return interviewRepository.findByUserId(userId);
    }

    /**
     * 面试结束并写报告；report 为空则报告标记失败（F-45）
     */
    public InterviewEntity complete(Long id, Long userId, String report) {
        InterviewEntity e = get(id, userId)
                .orElseThrow(() -> new IllegalArgumentException("面试不存在"));
        e.setStatus("COMPLETED");
        e.setFinishedAt(LocalDateTime.now());
        if (report != null && !report.isBlank()) {
            e.setReport(report);
            e.setReportStatus("READY");
        } else {
            e.setReportStatus("FAILED");
        }
        InterviewEntity saved = interviewRepository.save(e);
        log.info("[Interview] completed id={}, reportStatus={}", id, saved.getReportStatus());
        return saved;
    }

    /**
     * 重新生成报告（F-45）
     */
    public InterviewEntity updateReport(Long id, Long userId, String report) {
        InterviewEntity e = get(id, userId)
                .orElseThrow(() -> new IllegalArgumentException("面试不存在"));
        e.setReport(report);
        e.setReportStatus(report == null || report.isBlank() ? "FAILED" : "READY");
        return interviewRepository.save(e);
    }

    /**
     * 删除指定面试记录
     */
    public boolean delete(Long id, Long userId) {
        InterviewEntity e = get(id, userId)
                .orElseThrow(() -> new IllegalArgumentException("面试不存在"));
        boolean removed = interviewRepository.deleteByIdAndUserId(e.getId(), userId);
        log.info("[Interview] deleted id={}, userId={}, removed={}", id, userId, removed);
        return removed;
    }
}
