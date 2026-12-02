package com.trinhcong1120.survey_service.report_engine.config;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Configuration properties for Custom Report Engine 3.1. */
@Component
@ConfigurationProperties(prefix = "report.engine")
public class ReportEngineProperties {

  private int queryTimeoutSeconds = 15;
  private int maxGroups = 100;
  private long slowQueryThresholdMs = 1000L;
  private Map<String, Boolean> flags = new LinkedHashMap<>();

  public int getQueryTimeoutSeconds() {
    return queryTimeoutSeconds;
  }

  public void setQueryTimeoutSeconds(int queryTimeoutSeconds) {
    this.queryTimeoutSeconds = queryTimeoutSeconds;
  }

  public int getMaxGroups() {
    return maxGroups;
  }

  public void setMaxGroups(int maxGroups) {
    this.maxGroups = maxGroups;
  }

  public long getSlowQueryThresholdMs() {
    return slowQueryThresholdMs;
  }

  public void setSlowQueryThresholdMs(long slowQueryThresholdMs) {
    this.slowQueryThresholdMs = slowQueryThresholdMs;
  }

  public Map<String, Boolean> getFlags() {
    return flags;
  }

  public void setFlags(Map<String, Boolean> flags) {
    this.flags = flags;
  }
}

