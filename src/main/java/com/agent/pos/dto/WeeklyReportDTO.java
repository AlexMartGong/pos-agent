package com.agent.pos.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record WeeklyReportDTO(
        LocalDate startDate,
        LocalDate endDate,
        List<WeeklyReportDayDTO> days,
        BigDecimal totalCollected,
        BigDecimal totalOnCredit,
        int totalTickets
) {}
