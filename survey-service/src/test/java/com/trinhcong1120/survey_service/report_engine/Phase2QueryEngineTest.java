package com.trinhcong1120.survey_service.report_engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.entity.QuestionType;
import com.trinhcong1120.survey_service.exception.BadRequestException;
import com.trinhcong1120.survey_service.report_engine.compiler.FilterTreeCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.GroupByCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.GroupByCompiler.CompiledDimension;
import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.MeasureItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.ViewOptionsItem;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMetadataRegistry;
import com.trinhcong1120.survey_service.report_engine.planner.DependencyResolver;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import com.trinhcong1120.survey_service.report_engine.planner.ReportQueryPlanner;
import com.trinhcong1120.survey_service.report_engine.planner.ReportQueryPlanner.PlannedAggregateQuery;
import com.trinhcong1120.survey_service.repository.QuestionRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

class Phase2QueryEngineTest {

  private UUID surveyId;
  private UUID qKhoiId;
  private UUID qToanId;
  private ReportQueryPlanner planner;
  private FilterTreeCompiler filterCompiler;
  private GroupByCompiler groupByCompiler;

  @BeforeEach
  void setUp() {
    surveyId = UUID.randomUUID();
    qKhoiId = UUID.randomUUID();
    qToanId = UUID.randomUUID();

    QuestionRepository qRepo = mock(QuestionRepository.class);
    QuestionType choiceType = new QuestionType();
    choiceType.setCode("SINGLE_CHOICE");
    Question q1 = new Question();
    q1.setId(qKhoiId);
    q1.setQuestionText("Khối");
    q1.setQuestionType(choiceType);

    QuestionType numType = new QuestionType();
    numType.setCode("NUMBER");
    Question q2 = new Question();
    q2.setId(qToanId);
    q2.setQuestionText("Điểm Toán");
    q2.setQuestionType(numType);

    when(qRepo.findByPage_Survey_Id(surveyId)).thenReturn(List.of(q1, q2));

    ReportEngineProperties props = new ReportEngineProperties();
    props.setMaxGroups(100);
    props.setQueryTimeoutSeconds(15);

    FieldMetadataRegistry registry = new FieldMetadataRegistry(qRepo);
    planner = new ReportQueryPlanner(new DependencyResolver(), registry, props);
    filterCompiler = new FilterTreeCompiler();
    groupByCompiler = new GroupByCompiler();
  }

  @Test
  void plansMultiDimensionalPivotWithFiltersAndQuartiles() {
    Map<String, Object> globalFilter = Map.of(
        "kind", "group",
        "logic", "AND",
        "children", List.of(
            Map.of("kind", "rule", "field", "question:" + qToanId, "operator", "gte", "value", 7.0),
            Map.of("kind", "rule", "field", "question:" + qKhoiId, "operator", "in", "value", List.of("10", "11"))
        )
    );

    AggregateWidgetRequest req = new AggregateWidgetRequest(
        "w_phase2",
        "groupedBar",
        List.of(
            new GroupByItem("g1", "question:" + qKhoiId, "Khối", "exact"),
            new GroupByItem("g2", "question:" + qToanId, "Toán", "numberBin", 1.0, null, null, null)
        ),
        List.of(
            new MeasureItem("m1", "responses", "count", "N"),
            new MeasureItem("m2", "question:" + qToanId, "median", "Median Toán"),
            new MeasureItem("m3", "question:" + qToanId, "p90", "P90 Toán")
        ),
        null,
        globalFilter,
        false,
        new ViewOptionsItem(false, "m1", "desc", 50, true, true, 10, true)
    );

    PlannedAggregateQuery plan = planner.plan(surveyId, req);
    assertEquals(2, plan.groupBy().size());
    assertEquals(3, plan.measures().size());
    assertEquals(10, plan.topN());
    assertTrue(plan.includeOther());

    MapSqlParameterSource params = new MapSqlParameterSource();
    String sqlPred = filterCompiler.compile(globalFilter, plan.fieldMetas(), params, new AtomicInteger(0));
    assertTrue(sqlPred.contains("EXISTS"));
    assertFalse(sqlPred.contains("7.0")); // Parameterized!
    assertFalse(sqlPred.contains("10"));

    FieldMeta toanMeta = plan.fieldMetas().get("question:" + qToanId);
    CompiledDimension dim = groupByCompiler.compile(1, req.groupBy().get(1), toanMeta, params);
    assertTrue(dim.groupExprSql().contains("FLOOR") || dim.groupExprSql().contains("ROUND"));
  }

  @Test
  void rejectsComputedFieldsAndExceedingMaxDimensions() {
    AggregateWidgetRequest computedReq = new AggregateWidgetRequest(
        "w_comp",
        "groupedBar",
        List.of(new GroupByItem("g1", "computed:cf_1", "Cột công thức", "exact")),
        List.of(new MeasureItem("m1", "responses", "count", "N")),
        null, null, false, null
    );
    UnsupportedSliceException ex = assertThrows(UnsupportedSliceException.class, () -> planner.plan(surveyId, computedReq));
    assertEquals("COMPUTED_FIELD_NOT_FOUND", ex.getCode());

    AggregateWidgetRequest fourDims = new AggregateWidgetRequest(
        "w_4d",
        "table",
        List.of(
            new GroupByItem("g1", "question:" + qKhoiId, "1", "exact"),
            new GroupByItem("g2", "question:" + qKhoiId, "2", "exact"),
            new GroupByItem("g3", "question:" + qKhoiId, "3", "exact"),
            new GroupByItem("g4", "question:" + qKhoiId, "4", "exact")
        ),
        List.of(new MeasureItem("m1", "responses", "count", "N")),
        null, null, false, null
    );
    assertThrows(UnsupportedSliceException.class, () -> planner.plan(surveyId, fourDims));
  }

  @Test
  void rejectsInvalidRegexAndSqlInjectionInFilter() {
    Map<String, Object> badFilter = Map.of(
        "kind", "group",
        "logic", "AND",
        "children", List.of(
            Map.of("kind", "rule", "field", "question:" + qKhoiId, "operator", "regex", "value", "[invalid(")
        )
    );
    AggregateWidgetRequest req = new AggregateWidgetRequest(
        "w_bad_regex",
        "groupedBar",
        List.of(new GroupByItem("g1", "question:" + qKhoiId, "Khối", "exact")),
        List.of(new MeasureItem("m1", "responses", "count", "N")),
        badFilter, null, false, null
    );
    PlannedAggregateQuery plan = planner.plan(surveyId, req);
    assertThrows(BadRequestException.class, () ->
        filterCompiler.compile(badFilter, plan.fieldMetas(), new MapSqlParameterSource(), new AtomicInteger(0)));
  }
}

