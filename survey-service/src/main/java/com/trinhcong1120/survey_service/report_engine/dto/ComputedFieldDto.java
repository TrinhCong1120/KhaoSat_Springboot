package com.trinhcong1120.survey_service.report_engine.dto;

import java.util.List;

/** Computed field specification sent from Frontend dashboard / report definition. */
public record ComputedFieldDto(
    String id,
    String name,
    String kind,
    String sourceField,
    String extractType,
    String pattern,
    String method,
    Double step,
    Integer binCount,
    List<Double> edges,
    List<String> labels,
    List<CustomBinRangeDto> customRanges,
    String part,
    String expression,
    String outputType
) {
  public record CustomBinRangeDto(
      String label,
      Double min,
      Double max
  ) {}
}

