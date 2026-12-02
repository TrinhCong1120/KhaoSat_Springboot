package com.trinhcong1120.survey_service.report_engine.dto;

import java.util.List;
import java.util.Map;

/** Request payload for POST /api/Reports/survey/{surveyId}/export (Phase 7 Streaming Excel). */
public record ServerExportRequest(
    String surveyTitle,
    String reportName,
    Map<String, Object> globalFilterTree,
    List<ComputedFieldDto> computedFields,
    List<ExportWidgetItem> widgets,
    IncludeSheets includeSheets,
    Boolean includePii,
    List<String> detailFieldRefs,
    List<String> maskedFieldRefs
) {
  public record ExportWidgetItem(
      String title,
      String displayMode,
      AggregateWidgetRequest query
  ) {}

  public record IncludeSheets(
      Boolean overview,
      Boolean summary,
      Boolean details
  ) {}
}

