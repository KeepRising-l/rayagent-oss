package cn.ray.agent.mapper;

import cn.ray.agent.entity.DailyReviewReportEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.util.List;

@Mapper
public interface DailyReviewReportMapper {

    DailyReviewReportEntity findByUserAndDate(@Param("userId") Long userId, @Param("reportDate") LocalDate reportDate);

    List<DailyReviewReportEntity> listRecentByUser(@Param("userId") Long userId, @Param("limit") int limit);

    int insertReport(DailyReviewReportEntity report);

    int updateReport(DailyReviewReportEntity report);
}
