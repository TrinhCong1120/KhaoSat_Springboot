package com.trinhcong1120.survey_service.report_engine.flags;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "report_feature_flags")
public class ReportFeatureFlagEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  private UUID id;

  @Column(name = "flag_key", nullable = false, length = 100)
  private String flagKey;

  @Column(name = "survey_id")
  private UUID surveyId;

  @Column(name = "user_id")
  private UUID userId;

  @Column(name = "enabled", nullable = false)
  private boolean enabled = false;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt = Instant.now();

  public UUID getId() { return id; }
  public void setId(UUID id) { this.id = id; }

  public String getFlagKey() { return flagKey; }
  public void setFlagKey(String flagKey) { this.flagKey = flagKey; }

  public UUID getSurveyId() { return surveyId; }
  public void setSurveyId(UUID surveyId) { this.surveyId = surveyId; }

  public UUID getUserId() { return userId; }
  public void setUserId(UUID userId) { this.userId = userId; }

  public boolean isEnabled() { return enabled; }
  public void setEnabled(boolean enabled) { this.enabled = enabled; }

  public Instant getUpdatedAt() { return updatedAt; }
  public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}

