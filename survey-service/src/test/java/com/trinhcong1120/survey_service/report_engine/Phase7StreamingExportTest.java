package com.trinhcong1120.survey_service.report_engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trinhcong1120.survey_service.entity.Question;
import com.trinhcong1120.survey_service.entity.QuestionType;
import com.trinhcong1120.survey_service.report_engine.cache.ReportAggregateCacheService;
import com.trinhcong1120.survey_service.report_engine.compiler.ComputedFieldCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.FilterTreeCompiler;
import com.trinhcong1120.survey_service.report_engine.compiler.SafeSqlCompiler;
import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.GroupByItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetRequest.MeasureItem;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse.ResultCellDto;
import com.trinhcong1120.survey_service.report_engine.dto.AggregateWidgetResponse.ResultRowDto;
import com.trinhcong1120.survey_service.report_engine.dto.ServerExportRequest;
import com.trinhcong1120.survey_service.report_engine.dto.ServerExportRequest.ExportWidgetItem;
import com.trinhcong1120.survey_service.report_engine.dto.ServerExportRequest.IncludeSheets;
import com.trinhcong1120.survey_service.report_engine.export.StreamingExcelExportService;
import com.trinhcong1120.survey_service.report_engine.metadata.FieldMetadataRegistry;
import com.trinhcong1120.survey_service.report_engine.metrics.ReportEngineMetrics;
import com.trinhcong1120.survey_service.report_engine.planner.DependencyResolver;
import com.trinhcong1120.survey_service.report_engine.planner.ReportQueryPlanner;
import com.trinhcong1120.survey_service.repository.QuestionRepository;
import com.trinhcong1120.survey_service.repository.QuestionValidationRuleRepository;
import com.trinhcong1120.survey_service.service.PiiDetectionService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class Phase7StreamingExportTest {

  @Test
  void shouldStreamValidThreeSheetWorkbookWithPiiMasking() throws Exception {
    UUID surveyId = UUID.randomUUID();
    UUID qEmailId = UUID.randomUUID();
    UUID respId = UUID.randomUUID();

    QuestionType textType = new QuestionType();
    textType.setCode("SHORT_TEXT");
    Question qEmail = new Question();
    qEmail.setId(qEmailId);
    qEmail.setQuestionText("Email sinh viên");
    qEmail.setQuestionType(textType);

    QuestionRepository qRepo = mock(QuestionRepository.class);
    when(qRepo.findByPage_Survey_Id(surveyId)).thenReturn(List.of(qEmail));

    NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    when(jdbc.queryForObject(contains("FROM responses WHERE survey_id"), any(MapSqlParameterSource.class), eq(Long.class)))
        .thenReturn(1L);
    when(jdbc.queryForObject(contains("FROM responses r WHERE"), any(MapSqlParameterSource.class), eq(Long.class)))
        .thenReturn(1L);
    when(jdbc.queryForList(contains("FROM responses r"), any(MapSqlParameterSource.class)))
        .thenReturn(List.of(Map.of("id", respId, "request_id", "REQ-001", "submitted_at", Timestamp.from(Instant.now()))))
        .thenReturn(List.of());
    when(jdbc.queryForList(contains("FROM answers a"), any(MapSqlParameterSource.class)))
        .thenReturn(List.of(Map.of("response_id", respId, "question_id", qEmailId, "display_val", "nguyen@example.com")));

    ReportAggregateCacheService cache = mock(ReportAggregateCacheService.class);
    AggregateWidgetResponse widgetRes = AggregateWidgetResponse.success(
        "w1", 1, 1, List.of("10A1"), List.of(),
        List.of(new ResultRowDto("10A1", List.of("10A1"), List.of(),
            Map.of("m1", new ResultCellDto(1.0, "1", List.of(), true, false)))),
        null, null, 12);
    when(cache.executeWithCacheAndSingleFlight(eq(surveyId), anyString(), any(), any())).thenReturn(widgetRes);

    ReportEngineProperties props = new ReportEngineProperties();
    StreamingExcelExportService service = new StreamingExcelExportService(
        jdbc,
        qRepo,
        new FieldMetadataRegistry(qRepo),
        new DependencyResolver(),
        new FilterTreeCompiler(),
        new ComputedFieldCompiler(),
        mock(ReportQueryPlanner.class),
        mock(SafeSqlCompiler.class),
        cache,
        new PiiDetectionService(mock(QuestionValidationRuleRepository.class)),
        new ReportEngineMetrics(null, props, null)
    );

    AggregateWidgetRequest wq = new AggregateWidgetRequest(
        "w1", "groupedBar",
        List.of(new GroupByItem("g1", "question:" + qEmailId, "Lớp", "exact")),
        List.of(new MeasureItem("m1", "responses", "count", "Số phiếu")),
        null, null, false, null
    );
    ServerExportRequest req = new ServerExportRequest(
        "Khảo sát Test",
        "Báo cáo Test",
        null,
        List.of(),
        List.of(new ExportWidgetItem("Khối 1", "chart", wq)),
        new IncludeSheets(true, true, true),
        false,
        List.of("question:" + qEmailId),
        List.of()
    );

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    service.streamExcel(surveyId, "user1", req, out);

    try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(out.toByteArray()))) {
      assertEquals(3, wb.getNumberOfSheets());
      assertNotNull(wb.getSheet("Tong_quan"));
      assertNotNull(wb.getSheet("Tong_hop_cac_khoi"));
      assertNotNull(wb.getSheet("Du_lieu_chi_tiet"));

      String detailVal = wb.getSheet("Du_lieu_chi_tiet").getRow(1).getCell(3).getStringCellValue();
      assertFalse(detailVal.contains("nguyen@example.com"));
      assertTrue(detailVal.contains("*"));
    }
  }
}

