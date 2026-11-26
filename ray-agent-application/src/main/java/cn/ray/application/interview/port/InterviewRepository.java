package cn.ray.application.interview.port;

import cn.ray.application.interview.model.InterviewEntity;

import java.util.List;
import java.util.Optional;

/**
 * 面试仓储
 */
public interface InterviewRepository {

    InterviewEntity save(InterviewEntity interview);

    Optional<InterviewEntity> findById(Long id);

    List<InterviewEntity> findByUserId(Long userId);

    Optional<InterviewEntity> findInProgressByUserId(Long userId);

    default boolean deleteByIdAndUserId(Long id, Long userId) {
        return false;
    }
}
