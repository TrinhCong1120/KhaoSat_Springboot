package com.trinhcong1120.survey_service.report_engine.metadata;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.exception.BadRequestException;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.DataType;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.StorageMapping;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import com.trinhcong1120.survey_service.repository.QuestionRepository;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Field Metadata Registry for Report Engine 3.1.
 * Validates that requested fields belong to the target survey and maps them to storage tables.
 */
@Service
@Transactional(readOnly = true)
public class FieldMetadataRegistry {

  private static final Set<String> CHOICE_TYPES = Set.of(
      "SINGLE_CHOICE", "MULTIPLE_CHOICE", "DROPDOWN", "YES_NO", "TRUE_FALSE", "CHECKBOX"
  );

  private static final Set<String> NUMERIC_TYPES = Set.of(
      "NUMBER", "SCALE", "RATING", "SLIDER", "LINEAR_SCALE"
  );

  private static final Set<String> DATE_TYPES = Set.of("DATE", "DATETIME", "TIME");
  private static final Set<String> ADDRESS_TYPES = Set.of("ADDRESS", "PROVINCE_WARD");
  private static final Set<String> MATRIX_TYPES = Set.of("MATRIX", "MATRIX_RADIO", "MATRIX_CHECKBOX", "MATRIX_INPUT");

  private final QuestionRepository questionRepository;
  private final Cache<UUID, List<Question>> surveyQuestionsCache = Caffeine.newBuilder()
      .maximumSize(500)
      .expireAfterWrite(Duration.ofSeconds(60))
      .build();

  public FieldMetadataRegistry(QuestionRepository questionRepository) {
    this.questionRepository = questionRepository;
  }

  public FieldMeta resolveRequired(UUID surveyId, String fieldRef) {
    return resolveAll(surveyId, Set.of(fieldRef)).get(fieldRef);
  }

  public List<Question> findQuestionsBySurvey(UUID surveyId) {
    if (surveyId == null) {
      return List.of();
    }
    List<Question> cached = surveyQuestionsCache.getIfPresent(surveyId);
    if (cached != null) {
      return cached;
    }
    List<Question> loaded = questionRepository.findByPageSurveyIdWithTypeAndParent(surveyId);
    surveyQuestionsCache.put(surveyId, loaded);
    return loaded;
  }

  public Map<String, FieldMeta> resolveAll(UUID surveyId, Set<String> fieldRefs) {
    Map<String, FieldMeta> result = new LinkedHashMap<>();
    if (fieldRefs == null || fieldRefs.isEmpty()) {
      return result;
    }

    Map<UUID, Question> questionsById = null;
    for (String ref : fieldRefs) {
      if (ref == null || ref.isBlank() || "responses".equals(ref)) {
        continue;
      }
      if (ref.startsWith("computed:")) {
        result.put(ref, new FieldMeta(
            ref, null, null, ref, "COMPUTED",
            DataType.TEXT, StorageMapping.COMPUTED_EXPRESSION, true, true,
            Set.of("count", "sum", "avg", "min", "max", "median", "p90", "stddev", "percentOfTotal")
        ));
        continue;
      }
      if (ref.startsWith("system:")) {
        result.put(ref, resolveSystemField(ref));
        continue;
      }
      if (!ref.startsWith("question:")) {
        throw new BadRequestException("FieldRef không hợp lệ: " + ref);
      }

      if (questionsById == null) {
        List<Question> questions = findQuestionsBySurvey(surveyId);
        questionsById = new HashMap<>(questions.size());
        for (Question q : questions) {
          if (q.getId() != null) {
            questionsById.put(q.getId(), q);
          }
        }
      }

      String rest = ref.substring("question:".length());
      int colonIdx = rest.indexOf(':');
      String rawQid = colonIdx >= 0 ? rest.substring(0, colonIdx) : rest;
      String matrixRowKey = colonIdx >= 0 ? rest.substring(colonIdx + 1) : null;

      UUID questionId;
      try {
        questionId = UUID.fromString(rawQid);
      } catch (IllegalArgumentException ex) {
        throw new BadRequestException("Question ID không hợp lệ: " + rawQid);
      }

      Question question = questionsById.get(questionId);
      if (question == null) {
        throw new BadRequestException("Câu hỏi không thuộc khảo sát này: " + questionId);
      }

      result.put(ref, buildQuestionMeta(ref, question, matrixRowKey));
    }
    return result;
  }

  private FieldMeta resolveSystemField(String ref) {
    return switch (ref) {
      case "system:submittedAt" -> new FieldMeta(
          ref, null, null, "Thời gian nộp", "SYSTEM_DATE",
          DataType.DATE, StorageMapping.RESPONSES_TABLE, true, false,
          Set.of("count", "dateDay", "dateMonth", "dateQuarter", "dateYear", "dateWeekday", "dateHour")
      );
      case "system:answeredQuestionCount" -> new FieldMeta(
          ref, null, null, "Số câu đã trả lời", "SYSTEM_NUMBER",
          DataType.NUMBER, StorageMapping.RESPONSES_TABLE, true, true,
          Set.of("count", "sum", "avg", "min", "max", "median", "p90", "stddev")
      );
      case "system:applicableQuestionCount" -> new FieldMeta(
          ref, null, null, "Số câu áp dụng", "SYSTEM_NUMBER",
          DataType.NUMBER, StorageMapping.RESPONSES_TABLE, true, true,
          Set.of("count", "sum", "avg", "min", "max", "median", "p90", "stddev")
      );
      case "system:durationMs", "system:totalScore" -> throw new UnsupportedSliceException(
          "SYSTEM_DERIVED_FIELD",
          "Trường hệ thống " + ref + " sẽ được hỗ trợ đầy đủ ở Phase 4/9");
      default -> throw new BadRequestException("Trường hệ thống không hợp lệ: " + ref);
    };
  }

  private FieldMeta buildQuestionMeta(String ref, Question question, String matrixRowKey) {
    String typeCode = question.getQuestionType() != null && question.getQuestionType().getCode() != null
        ? question.getQuestionType().getCode().trim().toUpperCase()
        : "SHORT_TEXT";

    if (matrixRowKey != null && !matrixRowKey.isBlank()) {
      if (!matrixRowKey.matches("^[a-zA-Z0-9_\\-]{1,64}$")) {
        throw new BadRequestException("Matrix row key không hợp lệ: " + matrixRowKey);
      }
      return new FieldMeta(
          ref, question.getId(), matrixRowKey, question.getQuestionText(), typeCode,
          DataType.MATRIX, StorageMapping.MATRIX_DATA_JSON, true, true,
          Set.of("count", "sum", "avg", "min", "max", "median", "p90", "stddev")
      );
    }

    DataType dataType;
    StorageMapping mapping;
    if (CHOICE_TYPES.contains(typeCode)) {
      dataType = DataType.CHOICE;
      mapping = StorageMapping.ANSWER_OPTIONS_TABLE;
    } else if (NUMERIC_TYPES.contains(typeCode)) {
      dataType = DataType.NUMBER;
      mapping = StorageMapping.ANSWERS_TABLE;
    } else if (DATE_TYPES.contains(typeCode)) {
      dataType = DataType.DATE;
      mapping = StorageMapping.ANSWERS_TABLE;
    } else if (ADDRESS_TYPES.contains(typeCode)) {
      dataType = DataType.ADDRESS;
      mapping = StorageMapping.ANSWERS_TABLE;
    } else if (MATRIX_TYPES.contains(typeCode)) {
      dataType = DataType.MATRIX;
      mapping = StorageMapping.MATRIX_DATA_JSON;
    } else {
      dataType = DataType.TEXT;
      mapping = StorageMapping.ANSWERS_TABLE;
    }

    return new FieldMeta(
        ref,
        question.getId(),
        null,
        question.getQuestionText(),
        typeCode,
        dataType,
        mapping,
        true,
        true,
        Set.of("count", "sum", "avg", "min", "max", "median", "p90", "stddev", "percentOfTotal", "percentOfOption")
    );
  }
}
