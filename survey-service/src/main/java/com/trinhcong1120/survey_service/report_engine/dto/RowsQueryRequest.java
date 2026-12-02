package com.trinhcong1120.survey_service.report_engine.dto;

import java.util.List;
import java.util.Map;

/** Request payload for POST /api/Reports/survey/{surveyId}/rows/query. */
public record RowsQueryRequest(
    List<String> fields,
    Map<String, Object> filters,
    SortSpec sort,
    PageSpec page,
    Boolean includePii,
    List<ComputedFieldDto> computedFields
) {
  public RowsQueryRequest(
      List<String> fields,
      Map<String, Object> filters,
      SortSpec sort,
      PageSpec page,
      Boolean includePii) {
    this(fields, filters, sort, page, includePii, null);
  }
  public record SortSpec(
      String field,
      String direction
  ) {}

  public record PageSpec(
      Integer limit,
      String cursor
  ) {}
}

