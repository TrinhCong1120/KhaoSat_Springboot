package com.trinhcong1120.survey_service.report_engine.flags;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReportFeatureFlagRepository extends JpaRepository<ReportFeatureFlagEntity, UUID> {

  @Query("""
      SELECT f FROM ReportFeatureFlagEntity f
      WHERE (f.surveyId IS NULL OR f.surveyId = :surveyId)
        AND (f.userId IS NULL OR f.userId = :userId)
      """)
  List<ReportFeatureFlagEntity> findApplicableFlags(
      @Param("surveyId") UUID surveyId,
      @Param("userId") UUID userId
  );
}

