package com.trinhcong1120.survey_service.report_engine.dto;

import java.util.List;
import java.util.Map;

/** Response payload for POST /api/Reports/survey/{surveyId}/aggregate (Phase 1 & 2). */
public record AggregateWidgetResponse(
    String widgetId,
    String status,
    long totalResponses,
    long totalFilteredRecords,
    AggregateData data,
    List<ResultRowDto> rows,
    ResultRowDto grandTotalRow,
    PivotMatrixDto pivotMatrix,
    AggregateMeta meta,
    String errorCode,
    String errorMessage
) {
  public record AggregateData(
      List<String> categories,
      List<SeriesItem> series
  ) {}

  public record SeriesItem(
      String name,
      List<Number> data
  ) {}

  public record ResultCellDto(
      Double value,
      String displayValue,
      List<String> recordIds,
      Boolean isBest,
      Boolean isWorst
  ) {}

  public record ResultRowDto(
      String rowKey,
      List<String> groupValues,
      List<String> groupRecordIds,
      Map<String, ResultCellDto> cells
  ) {}

  public record BinnedTickMetaDto(
      String key,
      String displayLabel,
      double numericValue,
      double rangeMin,
      double rangeMax
  ) {}

  public record PivotMatrixDto(
      String rowFieldLabel,
      String colFieldLabel,
      String measureId,
      String measureLabel,
      List<String> rowKeys,
      List<String> colKeys,
      Map<String, Map<String, ResultCellDto>> cells,
      Map<String, ResultCellDto> rowTotals,
      Map<String, ResultCellDto> colTotals,
      ResultCellDto grandTotal,
      Map<String, BinnedTickMetaDto> tickMetaMap
  ) {}

  public record AggregateMeta(
      long executionTimeMs,
      String engine,
      int groupCount,
      Boolean cacheHit,
      Boolean isApproximate
  ) {
    public AggregateMeta(long executionTimeMs, String engine, int groupCount) {
      this(executionTimeMs, engine, groupCount, false, false);
    }
  }

  public AggregateWidgetResponse withCacheHit(boolean hit) {
    AggregateMeta nextMeta = meta != null
        ? new AggregateMeta(meta.executionTimeMs(), meta.engine(), meta.groupCount(), hit, Boolean.TRUE.equals(meta.isApproximate()))
        : new AggregateMeta(0, "server_v3", 0, hit, false);
    return new AggregateWidgetResponse(
        widgetId, status, totalResponses, totalFilteredRecords,
        data, rows, grandTotalRow, pivotMatrix, nextMeta, errorCode, errorMessage
    );
  }

  public static AggregateWidgetResponse success(
      String widgetId,
      long totalResponses,
      long totalFilteredRecords,
      List<String> categories,
      List<SeriesItem> series,
      List<ResultRowDto> rows,
      ResultRowDto grandTotalRow,
      PivotMatrixDto pivotMatrix,
      long executionTimeMs) {
    return success(widgetId, totalResponses, totalFilteredRecords, categories, series, rows, grandTotalRow, pivotMatrix, executionTimeMs, false, false);
  }

  public static AggregateWidgetResponse success(
      String widgetId,
      long totalResponses,
      long totalFilteredRecords,
      List<String> categories,
      List<SeriesItem> series,
      List<ResultRowDto> rows,
      ResultRowDto grandTotalRow,
      PivotMatrixDto pivotMatrix,
      long executionTimeMs,
      boolean cacheHit,
      boolean isApproximate) {
    return new AggregateWidgetResponse(
        widgetId,
        "success",
        totalResponses,
        totalFilteredRecords,
        new AggregateData(categories, series),
        rows,
        grandTotalRow,
        pivotMatrix,
        new AggregateMeta(executionTimeMs, "server_v3", rows != null ? rows.size() : categories.size(), cacheHit, isApproximate),
        null,
        null
    );
  }

  public static AggregateWidgetResponse unsupported(String widgetId, String code, String message) {
    return new AggregateWidgetResponse(
        widgetId,
        "unsupported",
        0,
        0,
        null,
        null,
        null,
        null,
        new AggregateMeta(0, "server_v3", 0),
        code,
        message
    );
  }
}
