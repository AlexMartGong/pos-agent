package com.agent.pos.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;

@JsonIgnoreProperties(ignoreUnknown = true)
public record WeeklyReportDayDTO(
        String dayName,
        String date,
        BigDecimal collected
) {}
