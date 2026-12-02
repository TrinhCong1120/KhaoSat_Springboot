package com.trinhcong1120.survey_service.report_engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.entity.QuestionType;
import com.trinhcong1120.survey_service.exception.BadRequestException;
import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.MeasureItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.ViewOptionsItem;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMeta.StorageMapping;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMetadataRegistry;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.PlannedBarCountQuery;
import com.trinhcong1120.survey_service.report_engine.planner.MinimalQueryPlanner.UnsupportedSliceException;
import com.trinhcong1120.survey_service.repository.QuestionRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MinimalQueryPlannerTest {

  private QuestionRepository questionRepository;
  private MinimalQueryPlanner planner;
  private UUID surveyId;
  private UUID questionId;

  @BeforeEach
  void setUp() {
    questionRepository = mock(QuestionRepository.class);
    ReportEngineProperties props = new ReportEngineProperties();
    props.setMaxGroups(100);
    props.setQueryTimeoutSeconds(15);

    FieldMetadataRegistry registry = new FieldMetadataRegistry(questionRepository);
    planner = new MinimalQueryPlanner(registry, props);

    surveyId = UUID.randomUUID();
    questionId = UUID.randomUUID();

    QuestionType qt = new QuestionType();
    qt.setCode("SINGLE_CHOICE");
    Question q = new Question();
    q.setId(questionId);
    q.setQuestionText("Khối");
    q.setQuestionType(qt);

    when(questionRepository.findByPage_Survey_Id(surveyId)).thenReturn(List.of(q));
  }

  @Test
  void plansValidBarCountQueryForChoiceField() {
    AggregateWidgetRequest req = new AggregateWidgetRequest(
        "w_khoi_bar",
        "groupedBar",
        List.of(new GroupByItem("g1", "question:" + questionId, "Khối", "exact")),
        List.of(new MeasureItem("m1", "responses", "count", "Số phiếu (N)")),
        null,
        null,
        false,
        new ViewOptionsItem(false, "m1", "desc", 500, false)
    );

    PlannedBarCountQuery plan = planner.plan(surveyId, req);
    assertEquals("w_khoi_bar", plan.widgetId());
    assertEquals(questionId, plan.groupField().questionId());
    assertEquals(StorageMapping.ANSWER_OPTIONS_TABLE, plan.groupField().storageMapping());
    assertEquals(100, plan.maxGroups()); // Clamped to properties.maxGroups
  }

  @Test
  void rejectsSqlInjectionAttemptInFieldRef() {
    AggregateWidgetRequest req = new AggregateWidgetRequest(
        "w_bad",
        "groupedBar",
        List.of(new GroupByItem("g1", "question:1234; DROP TABLE responses;--", "Bad", "exact")),
        List.of(new MeasureItem("m1", "responses", "count", "N")),
        null,
        null,
        false,
        null
    );

    assertThrows(BadRequestException.class, () -> planner.plan(surveyId, req));
  }

  @Test
  void rejectsFilterRulesInPhase1WithUnsupportedSlice() {
    AggregateWidgetRequest req = new AggregateWidgetRequest(
        "w_filtered",
        "groupedBar",
        List.of(new GroupByItem("g1", "question:" + questionId, "Khối", "exact")),
        List.of(new MeasureItem("m1", "responses", "count", "N")),
        Map.of("kind", "group", "logic", "AND", "children", List.of(Map.of("id", "r1"))),
        null,
        false,
        null
    );

    UnsupportedSliceException ex = assertThrows(UnsupportedSliceException.class, () -> planner.plan(surveyId, req));
    assertEquals("FILTER_NOT_SUPPORTED_IN_PHASE1", ex.getCode());
  }
}

