package com.trinhcong1120.survey_service.report_engine.dto;

import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.RowsQueryRequest.PageSpec;
import java.util.List;
import java.util.Map;

/** Request payload for POST /api/Reports/survey/{surveyId}/drill-down. */
public record DrillDownRequest(
    String widgetId,
    List<GroupByItem> groupBy,
    List<String> selectedGroupValues,
    Map<String, Object> filterTree,
    Map<String, Object> globalFilterTree,
    Boolean ignoreGlobalFilter,
    List<String> fields,
    PageSpec page,
    Boolean includePii,
    List<ComputedFieldDto> computedFields) {
  public DrillDownRequest(
      String widgetId,
      List<GroupByItem> groupBy,
      List<String> selectedGroupValues,
      Map<String, Object> filterTree,
      Map<String, Object> globalFilterTree,
      Boolean ignoreGlobalFilter,
      List<String> fields,
      PageSpec page,
      Boolean includePii) {
    this(widgetId, groupBy, selectedGroupValues, filterTree, globalFilterTree, ignoreGlobalFilter, fields, page,
        includePii, null);
  }
}
