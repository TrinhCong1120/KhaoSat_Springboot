package com.trinhcong1120.survey_service.report_engine.metadata;

import java.util.Set;
import java.util.UUID;

/** Metadata describing a queryable survey field for Report Engine 3.1. */
public record FieldMeta(
    String fieldRef,
    UUID questionId,
    String matrixRowKey,
    String questionText,
    String questionTypeCode,
    DataType dataType,
    StorageMapping storageMapping,
    boolean groupable,
    boolean aggregatable,
    Set<String> allowedOperations
) {
  public enum DataType {
    TEXT,
    NUMBER,
    DATE,
    CHOICE,
    MATRIX,
    ADDRESS,
    SYSTEM
  }

  public enum StorageMapping {
    ANSWERS_TABLE,
    ANSWER_OPTIONS_TABLE,
    RESPONSES_TABLE,
    MATRIX_DATA_JSON,
    COMPUTED_EXPRESSION
  }
}
