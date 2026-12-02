package com.trinhcong1120.survey_service.report_engine.dto;

import com.trinhcong1120.survey_service.dto.report.SurveyDatasetResponse.AnswerValue;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Response payload for /rows/query and /drill-down using Keyset Cursor Pagination. */
public record RowsQueryResponse(
    List<RowItemDto> items,
    String nextCursor,
    boolean hasMore,
    long totalCount,
    long executionTimeMs
) {
  public record RowItemDto(
      UUID id,
      UUID requestId,
      LocalDateTime submittedAt,
      Map<String, AnswerValue> answers
  ) {}
}

