package com.trinhcong1120.survey_service.report_engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.entity.QuestionType;
import com.trinhcong1120.survey_service.exception.BadRequestException;
import com.trinhcong1120.survey_service.report_engine.compiler.FilterTreeCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.GroupByCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.RowsQueryExecutor;
import com.trinhcong1120.survey_service.report_engine.compiler.RowsQueryExecutor.CursorPayload;
import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.DrillDownRequest;
import com.trinhcong1120.survey_service.report_engine.dto.RowsQueryRequest.PageSpec;
import com.trinhcong1120.survey_service.report_engine.dto.RowsQueryResponse;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMetadataRegistry;
import com.trinhcong1120.survey_service.report_engine.planner.DependencyResolver;
import com.trinhcong1120.survey_service.report_engine.planner.DrillDownPlanner;
import com.trinhcong1120.survey_service.repository.QuestionRepository;
import com.trinhcong1120.survey_service.repository.QuestionValidationRuleRepository;
import com.trinhcong1120.survey_service.service.PiiDetectionService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class Phase3RowsAndDrillDownTest {

  private UUID surveyId;
  private UUID qLopId;
  private RowsQueryExecutor rowsQueryExecutor;
  private DrillDownPlanner drillDownPlanner;
  private NamedParameterJdbcTemplate namedJdbc;

  @BeforeEach
  void setUp() {
    surveyId = UUID.randomUUID();
    qLopId = UUID.randomUUID();

    QuestionRepository qRepo = mock(QuestionRepository.class);
    QuestionType choiceType = new QuestionType();
    choiceType.setCode("SINGLE_CHOICE");
    Question qLop = new Question();
    qLop.setId(qLopId);
    qLop.setQuestionText("Lớp");
    qLop.setQuestionType(choiceType);
    when(qRepo.findByPage_Survey_Id(surveyId)).thenReturn(List.of(qLop));

    ReportEngineProperties props = new ReportEngineProperties();
    FieldMetadataRegistry metadataRegistry = new FieldMetadataRegistry(qRepo);
    DependencyResolver dependencyResolver = new DependencyResolver();
    FilterTreeCompiler filterTreeCompiler = new FilterTreeCompiler();
    GroupByCompiler groupByCompiler = new GroupByCompiler();
    namedJdbc = mock(NamedParameterJdbcTemplate.class);
    when(namedJdbc.getJdbcTemplate())
        .thenReturn(mock(org.springframework.jdbc.core.JdbcTemplate.class));
    PiiDetectionService piiDetectionService =
        new PiiDetectionService(mock(QuestionValidationRuleRepository.class));

    rowsQueryExecutor =
        new RowsQueryExecutor(
            namedJdbc,
            props,
            filterTreeCompiler,
            metadataRegistry,
            dependencyResolver,
            qRepo,
            piiDetectionService);
    drillDownPlanner =
        new DrillDownPlanner(
            metadataRegistry, filterTreeCompiler, groupByCompiler, rowsQueryExecutor);
  }

  @Test
  void encodeAndDecodeCursor_roundTripsSuccessfully() {
    UUID id = UUID.randomUUID();
    long epochMs = 1764000000123L;
    String encoded = RowsQueryExecutor.encodeCursor(new CursorPayload(epochMs, id));
    CursorPayload decoded = RowsQueryExecutor.decodeCursor(encoded);

    assertEquals(epochMs, decoded.submittedAtEpochMs());
    assertEquals(id, decoded.id());
  }

  @Test
  void decodeCursor_rejectsInvalidBase64OrMissingId() {
    assertThrows(BadRequestException.class, () -> RowsQueryExecutor.decodeCursor("not-valid-base64!!!"));
    String missingId = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString("{\"submittedAtEpochMs\":123}".getBytes());
    assertThrows(BadRequestException.class, () -> RowsQueryExecutor.decodeCursor(missingId));
  }

  @Test
  void clampLimit_enforcesDefaultAndMax100() {
    assertEquals(50, rowsQueryExecutor.clampLimit(null));
    assertEquals(1, rowsQueryExecutor.clampLimit(0));
    assertEquals(1, rowsQueryExecutor.clampLimit(-10));
    assertEquals(25, rowsQueryExecutor.clampLimit(25));
    assertEquals(100, rowsQueryExecutor.clampLimit(500));
  }

  @Test
  void drillDownPlanner_compilesGroupPredicateAndExecutes() {
    when(namedJdbc.queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class)))
        .thenReturn(0L);
    when(namedJdbc.query(anyString(), any(MapSqlParameterSource.class), any(org.springframework.jdbc.core.RowMapper.class)))
        .thenReturn(List.of());

    DrillDownRequest req =
        new DrillDownRequest(
            "w1",
            List.of(new GroupByItem("g1", "question:" + qLopId, "Lớp", null)),
            List.of("10B2"),
            Map.of("kind", "group", "logic", "AND", "children", List.of()),
            Map.of("kind", "group", "logic", "AND", "children", List.of()),
            false,
            List.of("question:" + qLopId),
            new PageSpec(200, null),
            false);

    RowsQueryResponse resp = drillDownPlanner.executeDrillDown(surveyId, req, false);
    assertNotNull(resp);
    assertEquals(0L, resp.totalCount());
    assertFalse(resp.hasMore());
    assertNull(resp.nextCursor());
    verify(namedJdbc, atLeastOnce())
        .queryForObject(contains("dd_val_0"), any(MapSqlParameterSource.class), eq(Long.class));
  }
}

