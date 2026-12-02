package com.trinhcong1120.survey_service.report_engine.compiler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trinhcong1120.survey_service.dto.report.SurveyDatasetResponse.AnswerValue;
import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler.CompiledComputedExpr;
import com.trinhcong1120.survey_service.report_engine.dto.ComputedFieldDto;
import com.trinhcong1120.survey_service.exception.BadRequestException;
import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.trinhcong1120.survey_service.report_engine.dto.RowsQueryRequest;
import com.trinhcong1120.survey_service.report_engine.dto.RowsQueryResponse;
import com.trinhcong1120.survey_service.report_engine.dto.RowsQueryResponse.RowItemDto;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMetadataRegistry;
import com.trinhcong1120.survey_service.report_engine.planner.DependencyResolver;
import com.trinhcong1120.survey_service.repository.QuestionRepository;
import com.trinhcong1120.survey_service.service.PiiDetectionService;
import com.trinhcong1120.survey_service.service.PiiDetectionService.PiiKind;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Executes paginated raw rows & drill-down queries using Keyset Cursor Pagination
 * on (submitted_at, id). Only loads answers for the <= 100 returned response IDs.
 */
@Service
public class RowsQueryExecutor {

  private static final int DEFAULT_LIMIT = 50;
  private static final int MAX_LIMIT = 100;
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final NamedParameterJdbcTemplate namedJdbc;
  private final ReportEngineProperties properties;
  private final FilterTreeCompiler filterTreeCompiler;
  private final FieldMetadataRegistry metadataRegistry;
  private final DependencyResolver dependencyResolver;
  private final ComputedFieldCompiler computedFieldCompiler;
  private final QuestionRepository questionRepository;
  private final PiiDetectionService piiDetectionService;

  @Autowired
  public RowsQueryExecutor(
      NamedParameterJdbcTemplate namedJdbc,
      ReportEngineProperties properties,
      FilterTreeCompiler filterTreeCompiler,
      FieldMetadataRegistry metadataRegistry,
      DependencyResolver dependencyResolver,
      ComputedFieldCompiler computedFieldCompiler,
      QuestionRepository questionRepository,
      PiiDetectionService piiDetectionService) {
    this.namedJdbc = namedJdbc;
    this.properties = properties;
    this.filterTreeCompiler = filterTreeCompiler;
    this.metadataRegistry = metadataRegistry;
    this.dependencyResolver = dependencyResolver;
    this.computedFieldCompiler = computedFieldCompiler;
    this.questionRepository = questionRepository;
    this.piiDetectionService = piiDetectionService;
  }

  public RowsQueryExecutor(
      NamedParameterJdbcTemplate namedJdbc,
      ReportEngineProperties properties,
      FilterTreeCompiler filterTreeCompiler,
      FieldMetadataRegistry metadataRegistry,
      DependencyResolver dependencyResolver,
      QuestionRepository questionRepository,
      PiiDetectionService piiDetectionService) {
    this(namedJdbc, properties, filterTreeCompiler, metadataRegistry, dependencyResolver,
        new ComputedFieldCompiler(), questionRepository, piiDetectionService);
  }

  public record CursorPayload(long submittedAtEpochMs, UUID id) {}

  @Transactional(readOnly = true)
  public RowsQueryResponse executeRowsQuery(UUID surveyId, RowsQueryRequest request, boolean includePii) {
    Map<String, Object> filters = request != null ? request.filters() : null;
    Set<String> filterFields = new LinkedHashSet<>();
    if (filters != null && !filters.isEmpty()) {
      // Collect fieldRefs from filterTree
      collectFilterFields(filters, filterFields);
    }
    List<ComputedFieldDto> computedFields = request != null && request.computedFields() != null
        ? request.computedFields() : Collections.emptyList();
    List<Question> surveyQuestions = !computedFields.isEmpty()
        ? metadataRegistry.findQuestionsBySurvey(surveyId) : Collections.emptyList();
    dependencyResolver.expandComputedDependencies(filterFields, computedFields, surveyQuestions);

    Map<String, FieldMeta> fieldMetas = metadataRegistry.resolveAll(surveyId, filterFields);

    MapSqlParameterSource params = new MapSqlParameterSource().addValue("surveyId", surveyId);
    AtomicInteger paramSeq = new AtomicInteger(0);
    Map<String, CompiledComputedExpr> computedExprs = computedFieldCompiler.compileAll(
        computedFields, fieldMetas, surveyQuestions, params, paramSeq);
    String filterSql = filterTreeCompiler.compile(filters, fieldMetas, params, paramSeq, computedExprs);

    boolean asc = request != null && request.sort() != null
        && "asc".equalsIgnoreCase(request.sort().direction());
    int limit = clampLimit(request != null && request.page() != null ? request.page().limit() : null);
    String cursor = request != null && request.page() != null ? request.page().cursor() : null;

    return executePaged(
        surveyId,
        "r.survey_id = :surveyId AND (" + filterSql + ")",
        "",
        params,
        request != null ? request.fields() : null,
        asc,
        limit,
        cursor,
        includePii
    );
  }

  @Transactional(readOnly = true)
  public RowsQueryResponse executePaged(
      UUID surveyId,
      String wherePredicateSql,
      String extraFromJoins,
      MapSqlParameterSource params,
      List<String> requestedFields,
      boolean asc,
      int limit,
      String cursorStr,
      boolean includePii) {
    long startNs = System.nanoTime();
    int timeoutSec = Math.max(1, properties.getQueryTimeoutSeconds());
    namedJdbc.getJdbcTemplate().setQueryTimeout(timeoutSec);
    namedJdbc.getJdbcTemplate().execute("SET LOCAL statement_timeout = '" + timeoutSec + "s'");

    params.addValue("surveyId", surveyId);

    Long totalObj = namedJdbc.queryForObject(
        "SELECT COUNT(DISTINCT r.id) FROM responses r " + extraFromJoins + " WHERE " + wherePredicateSql,
        params,
        Long.class
    );
    long totalCount = totalObj != null ? totalObj : 0L;
    if (totalCount == 0L) {
      long elapsed = Math.round((System.nanoTime() - startNs) / 1_000_000.0);
      return new RowsQueryResponse(Collections.emptyList(), null, false, 0L, elapsed);
    }

    String cursorPred = "";
    if (cursorStr != null && !cursorStr.isBlank()) {
      CursorPayload cp = decodeCursor(cursorStr);
      params.addValue("cursorTs", Timestamp.from(Instant.ofEpochMilli(cp.submittedAtEpochMs())));
      params.addValue("cursorId", cp.id());
      cursorPred = asc
          ? " AND (r.submitted_at > :cursorTs OR (r.submitted_at = :cursorTs AND r.id > :cursorId))"
          : " AND (r.submitted_at < :cursorTs OR (r.submitted_at = :cursorTs AND r.id < :cursorId))";
    }

    String dir = asc ? "ASC" : "DESC";
    params.addValue("fetchLimit", limit + 1);

    String pageSql = """
        SELECT DISTINCT r.id, r.request_id, r.submitted_at
        FROM responses r
        %s
        WHERE %s %s
        ORDER BY r.submitted_at %s, r.id %s
        LIMIT :fetchLimit
        """.formatted(extraFromJoins, wherePredicateSql, cursorPred, dir, dir);

    List<Map<String, Object>> pageRows = namedJdbc.queryForList(pageSql, params);
    boolean hasMore = pageRows.size() > limit;
    if (hasMore) {
      pageRows = pageRows.subList(0, limit);
    }

    if (pageRows.isEmpty()) {
      long elapsed = Math.round((System.nanoTime() - startNs) / 1_000_000.0);
      return new RowsQueryResponse(Collections.emptyList(), null, false, totalCount, elapsed);
    }

    List<UUID> responseIds = new ArrayList<>(pageRows.size());
    Map<UUID, RowMeta> metaByRespId = new LinkedHashMap<>();
    for (Map<String, Object> row : pageRows) {
      UUID rid = (UUID) row.get("id");
      UUID reqId = (UUID) row.get("request_id");
      Timestamp ts = (Timestamp) row.get("submitted_at");
      Instant inst = ts != null ? ts.toInstant() : Instant.EPOCH;
      responseIds.add(rid);
      metaByRespId.put(rid, new RowMeta(rid, reqId, inst));
    }

    // Batch-fetch answers ONLY for these <= 100 response IDs
    Set<UUID> allowedQIds = parseRequestedQuestionIds(requestedFields);
    List<Question> surveyQuestions = questionRepository.findByPage_Survey_Id(surveyId);
    Map<UUID, PiiKind> piiMap = piiDetectionService != null
        ? piiDetectionService.detectPiiQuestions(surveyId, surveyQuestions)
        : Collections.emptyMap();

    Map<UUID, Map<String, AnswerValue>> answersByResponse = loadAnswersForPage(
        responseIds, allowedQIds, piiMap, includePii);

    List<RowItemDto> items = new ArrayList<>(responseIds.size());
    for (UUID rid : responseIds) {
      RowMeta rm = metaByRespId.get(rid);
      LocalDateTime ldt = LocalDateTime.ofInstant(rm.submittedAt, ZoneOffset.UTC);
      items.add(new RowItemDto(
          rm.id,
          rm.requestId,
          ldt,
          answersByResponse.getOrDefault(rid, Collections.emptyMap())
      ));
    }

    String nextCursor = null;
    if (hasMore && !pageRows.isEmpty()) {
      RowMeta last = metaByRespId.get(responseIds.get(responseIds.size() - 1));
      nextCursor = encodeCursor(new CursorPayload(last.submittedAt.toEpochMilli(), last.id));
    }

    long elapsed = Math.round((System.nanoTime() - startNs) / 1_000_000.0);
    return new RowsQueryResponse(items, nextCursor, hasMore, totalCount, elapsed);
  }

  private Map<UUID, Map<String, AnswerValue>> loadAnswersForPage(
      List<UUID> responseIds,
      Set<UUID> allowedQIds,
      Map<UUID, PiiKind> piiMap,
      boolean includePii) {
    MapSqlParameterSource p = new MapSqlParameterSource().addValue("responseIds", responseIds);
    String qFilter = "";
    if (!allowedQIds.isEmpty()) {
      p.addValue("questionIds", allowedQIds);
      qFilter = " AND a.question_id IN (:questionIds)";
    }

    String sql = """
        SELECT a.id AS answer_id, a.response_id, a.question_id,
               a.answer_text, a.answer_number, a.answer_date,
               a.province, a.ward, a.address_detail, a.matrix_data,
               o.id AS option_id, o.option_text
        FROM answers a
        LEFT JOIN answer_options ao ON ao.answer_id = a.id
        LEFT JOIN options o ON o.id = ao.option_id
        WHERE a.response_id IN (:responseIds) %s
        ORDER BY a.response_id, a.question_id
        """.formatted(qFilter);

    List<Map<String, Object>> rows = namedJdbc.queryForList(sql, p);
    Map<UUID, Map<String, AnswerValue>> byResp = new HashMap<>();
    Map<UUID, AnswerValue> byAnswerId = new HashMap<>();

    for (Map<String, Object> r : rows) {
      UUID respId = (UUID) r.get("response_id");
      UUID qId = (UUID) r.get("question_id");
      UUID ansId = (UUID) r.get("answer_id");
      if (respId == null || qId == null || ansId == null) continue;

      AnswerValue av = byAnswerId.get(ansId);
      if (av == null) {
        av = new AnswerValue();
        av.setText(r.get("answer_text") != null ? String.valueOf(r.get("answer_text")) : null);
        if (r.get("answer_number") instanceof Number n) {
          av.setNumber(n.doubleValue());
        }
        if (r.get("answer_date") != null) {
          av.setDate(String.valueOf(r.get("answer_date")));
        }
        av.setProvince(r.get("province") != null ? String.valueOf(r.get("province")) : null);
        av.setWard(r.get("ward") != null ? String.valueOf(r.get("ward")) : null);
        av.setAddressDetail(r.get("address_detail") != null ? String.valueOf(r.get("address_detail")) : null);
        av.setMatrixData(r.get("matrix_data") != null ? String.valueOf(r.get("matrix_data")) : null);
        byAnswerId.put(ansId, av);
        byResp.computeIfAbsent(respId, k -> new LinkedHashMap<>()).put(qId.toString(), av);
      }

      UUID optId = (UUID) r.get("option_id");
      String optText = r.get("option_text") != null ? String.valueOf(r.get("option_text")) : null;
      if (optId != null || optText != null) {
        if (av.getOptionIds() == null) av.setOptionIds(new ArrayList<>());
        if (av.getOptionTexts() == null) av.setOptionTexts(new ArrayList<>());
        if (optId != null) av.getOptionIds().add(optId.toString());
        if (optText != null) av.getOptionTexts().add(optText);
      }
    }

    // Format display text and apply PII masking
    for (Map<String, AnswerValue> ansMap : byResp.values()) {
      for (Map.Entry<String, AnswerValue> entry : ansMap.entrySet()) {
        AnswerValue av = entry.getValue();
        if (av.getOptionTexts() != null && !av.getOptionTexts().isEmpty()) {
          av.setFormatted(String.join(", ", av.getOptionTexts()));
        } else if (av.getNumber() != null) {
          av.setFormatted(av.getText() != null ? av.getText() : String.valueOf(av.getNumber()));
        } else if (av.getText() != null) {
          av.setFormatted(av.getText());
        } else if (av.getDate() != null) {
          av.setFormatted(av.getDate());
        } else if (av.getProvince() != null) {
          av.setFormatted(av.getProvince());
        } else if (av.getMatrixData() != null) {
          av.setFormatted(av.getMatrixData());
        } else {
          av.setFormatted("");
        }

        if (!includePii && piiDetectionService != null) {
          UUID qUuid = UUID.fromString(entry.getKey());
          if (piiMap.containsKey(qUuid)) {
            piiDetectionService.maskAnswerValue(piiMap.get(qUuid), av);
          }
        }
      }
    }
    return byResp;
  }

  public int clampLimit(Integer requested) {
    if (requested == null) return DEFAULT_LIMIT;
    return Math.max(1, Math.min(requested, MAX_LIMIT));
  }

  public static String encodeCursor(CursorPayload payload) {
    try {
      byte[] json = MAPPER.writeValueAsBytes(payload);
      return Base64.getUrlEncoder().withoutPadding().encodeToString(json);
    } catch (Exception ex) {
      throw new IllegalStateException("Failed to encode cursor", ex);
    }
  }

  public static CursorPayload decodeCursor(String cursor) {
    try {
      byte[] decoded = Base64.getUrlDecoder().decode(cursor);
      CursorPayload cp = MAPPER.readValue(decoded, CursorPayload.class);
      if (cp == null || cp.id() == null) {
        throw new BadRequestException("Cursor phân trang không hợp lệ");
      }
      return cp;
    } catch (BadRequestException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new BadRequestException("Cursor phân trang không hợp lệ");
    }
  }

  private Set<UUID> parseRequestedQuestionIds(List<String> fields) {
    if (fields == null || fields.isEmpty()) return Collections.emptySet();
    Set<UUID> ids = new LinkedHashSet<>();
    for (String f : fields) {
      if (f != null && f.startsWith("question:")) {
        String raw = f.substring("question:".length()).split(":")[0];
        try {
          ids.add(UUID.fromString(raw));
        } catch (IllegalArgumentException ignored) {}
      }
    }
    return ids;
  }

  @SuppressWarnings("unchecked")
  private void collectFilterFields(Map<String, Object> node, Set<String> out) {
    if (node == null) return;
    if ("rule".equals(node.get("kind")) && node.get("field") != null) {
      out.add(String.valueOf(node.get("field")));
      return;
    }
    if (node.get("children") instanceof List<?> children) {
      for (Object c : children) {
        if (c instanceof Map<?, ?> m) collectFilterFields((Map<String, Object>) m, out);
      }
    }
  }

  private record RowMeta(UUID id, UUID requestId, Instant submittedAt) {}
}

