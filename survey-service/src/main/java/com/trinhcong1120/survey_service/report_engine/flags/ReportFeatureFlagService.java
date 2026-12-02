package com.trinhcong1120.survey_service.report_engine.flags;

import com.trinhcong1120.survey_service.report_engine.config.ReportEngineProperties;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves Report Engine 3.1 feature flags with precedence:
 * (surveyId + userId) -> surveyId -> userId -> global DB -> application.yml defaults.
 */
@Service
@Transactional(readOnly = true)
public class ReportFeatureFlagService {

  public static final List<String> KNOWN_FLAGS = List.of(
      "custom_report_engine_v3",
      "server_aggregate_enabled",
      "server_rows_enabled",
      "server_formula_enabled",
      "server_export_enabled"
  );

  private final ReportFeatureFlagRepository repository;
  private final ReportEngineProperties properties;

  public ReportFeatureFlagService(
      ReportFeatureFlagRepository repository,
      ReportEngineProperties properties) {
    this.repository = repository;
    this.properties = properties;
  }

  public Map<String, Boolean> resolveFlags(UUID surveyId, UUID userId) {
    Map<String, Boolean> resolved = new LinkedHashMap<>();
    for (String key : KNOWN_FLAGS) {
      String propKey = key.replace('_', '-');
      boolean defaultVal = Boolean.TRUE.equals(properties.getFlags().getOrDefault(propKey, true));
      resolved.put(key, defaultVal);
    }

    List<ReportFeatureFlagEntity> rows = repository.findApplicableFlags(surveyId, userId);
    for (String key : KNOWN_FLAGS) {
      int bestPriority = -1;
      for (ReportFeatureFlagEntity row : rows) {
        if (!key.equals(row.getFlagKey())) continue;
        int priority = specificityPriority(row, surveyId, userId);
        if (priority > bestPriority) {
          bestPriority = priority;
          resolved.put(key, row.isEnabled());
        }
      }
    }
    return resolved;
  }

  private int specificityPriority(ReportFeatureFlagEntity row, UUID surveyId, UUID userId) {
    boolean matchSurvey = row.getSurveyId() != null && row.getSurveyId().equals(surveyId);
    boolean matchUser = row.getUserId() != null && row.getUserId().equals(userId);
    if (matchSurvey && matchUser) return 4;
    if (matchSurvey && row.getUserId() == null) return 3;
    if (row.getSurveyId() == null && matchUser) return 2;
    if (row.getSurveyId() == null && row.getUserId() == null) return 1;
    return -1;
  }
}

