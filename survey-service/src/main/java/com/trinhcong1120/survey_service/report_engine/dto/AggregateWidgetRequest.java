package com.trinhcong1120.survey_service.report_engine.dto;

import java.util.List;
import java.util.Map;

/** Request payload for POST /api/Reports/survey/{surveyId}/aggregate (Phase 1 & 2). */
public record AggregateWidgetRequest(
    String widgetId,
    String chartType,
    List<GroupByItem> groupBy,
    List<MeasureItem> measures,
    Map<String, Object> filterTree,
    Map<String, Object> globalFilterTree,
    Boolean ignoreGlobalFilter,
    ViewOptionsItem viewOptions,
    List<ComputedFieldDto> computedFields,
    Boolean previewMode
) {
  public AggregateWidgetRequest(
      String widgetId,
      String chartType,
      List<GroupByItem> groupBy,
      List<MeasureItem> measures,
      Map<String, Object> filterTree,
      Map<String, Object> globalFilterTree,
      Boolean ignoreGlobalFilter,
      ViewOptionsItem viewOptions,
      List<ComputedFieldDto> computedFields) {
    this(widgetId, chartType, groupBy, measures, filterTree, globalFilterTree,
        ignoreGlobalFilter, viewOptions, computedFields, false);
  }

  public AggregateWidgetRequest(
      String widgetId,
      String chartType,
      List<GroupByItem> groupBy,
      List<MeasureItem> measures,
      Map<String, Object> filterTree,
      Map<String, Object> globalFilterTree,
      Boolean ignoreGlobalFilter,
      ViewOptionsItem viewOptions) {
    this(widgetId, chartType, groupBy, measures, filterTree, globalFilterTree,
        ignoreGlobalFilter, viewOptions, null, false);
  }
  public record BinningConfig(
      String mode,
      Double stepSize,
      Double minTick,
      Double maxTick,
      Boolean fillEmptyTicks,
      Integer decimalPlaces
  ) {}

  public record GroupByItem(
      String id,
      String field,
      String label,
      String transform,
      Double binStep,
      Integer binCount,
      List<String> coalesceFields,
      BinningConfig binning
  ) {
    public GroupByItem(String id, String field, String label, String transform) {
      this(id, field, label, transform, null, null, null, null);
    }
  }

  public record MeasureItem(
      String id,
      String field,
      String agg,
      String label,
      List<String> coalesceFields,
      String targetOptionText,
      String targetOptionId,
      Boolean highlightBest,
      Boolean highlightWorst,
      String percentageScope
  ) {
    public MeasureItem(String id, String field, String agg, String label) {
      this(id, field, agg, label, null, null, null, null, null, null);
    }
  }

  public record ViewOptionsItem(
      Boolean showEmptyGroups,
      String sortBy,
      String sortDir,
      Integer maxGroups,
      Boolean includeGrandTotal,
      Boolean pivot,
      Integer topN,
      Boolean includeOther
  ) {
    public ViewOptionsItem(
        Boolean showEmptyGroups,
        String sortBy,
        String sortDir,
        Integer maxGroups,
        Boolean includeGrandTotal) {
      this(showEmptyGroups, sortBy, sortDir, maxGroups, includeGrandTotal, false, null, null);
    }
  }
}
