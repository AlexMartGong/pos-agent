package com.agent.pos.printer;

import com.agent.pos.config.CorsUtils;
import com.agent.pos.dto.WeeklyReportDTO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** POST /api/printer/print-weekly-report: siempre HTTP 200 con {success, error?} (405 solo para metodos no POST). */
public class WeeklyReportHandler implements HttpHandler {

    private static final Logger logger = LoggerFactory.getLogger(WeeklyReportHandler.class);

    private final ESCPOSPrinter printer;
    private final ObjectMapper objectMapper;

    public WeeklyReportHandler(ESCPOSPrinter printer, ObjectMapper objectMapper) {
        this.printer = printer;
        this.objectMapper = objectMapper;
    }

    @Override
    public void handle(HttpExchange exchange) {
        try {
            if (CorsUtils.handlePreflightIfOptions(exchange)) {
                return;
            }

            CorsUtils.addCorsHeaders(exchange);

            if (!"POST".equals(exchange.getRequestMethod())) {
                sendJson(exchange, 405, result("Metodo no permitido"));
                return;
            }

            String body;
            try (InputStream is = exchange.getRequestBody()) {
                body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }

            sendJson(exchange, 200, print(body));

        } catch (Exception e) {
            logger.error("Error inesperado en WeeklyReportHandler: {}", e.getMessage(), e);
            try {
                sendJson(exchange, 200, result("Error interno del servidor"));
            } catch (IOException ignored) {
            }
        }
    }

    private Map<String, Object> print(String body) {
        if (body.isBlank()) {
            return result("Body vacio");
        }

        WeeklyReportDTO report;
        try {
            report = objectMapper.readValue(body, WeeklyReportDTO.class);
        } catch (JsonProcessingException e) {
            logger.error("JSON invalido en resumen semanal: {}", e.getOriginalMessage());
            return result("JSON invalido: " + e.getOriginalMessage());
        }

        if (report.days() == null || report.days().isEmpty()) {
            return result("days es obligatorio");
        }

        if (report.days().size() > 7) {
            return result("days admite maximo 7 dias");
        }

        if (!isSaneAmount(report.totalCollected()) || !isSaneAmount(report.totalOnCredit())
                || report.days().stream().anyMatch(d -> d != null && !isSaneAmount(d.collected()))) {
            return result("Monto fuera de rango");
        }

        if (!printer.isAvailable()) {
            logger.error("Impresora no disponible para resumen semanal");
            return result("Impresora no disponible o desconectada");
        }

        try {
            printer.printWeeklyReport(report);
            logger.info("Resumen semanal {} a {} impreso", report.startDate(), report.endDate());
            return result(null);
        } catch (ESCPOSPrinter.PrinterException | IOException e) {
            logger.error("Error imprimiendo resumen semanal: {}", e.getMessage());
            return result("Error de impresora: " + e.getMessage());
        }
    }

    // "1e999999999" pesa 11 bytes pero %,.2f materializa mil millones de digitos (OOM); "1e-999999999" revienta setScale
    private static boolean isSaneAmount(BigDecimal amount) {
        return amount == null || (amount.scale() <= 10 && amount.precision() - amount.scale() <= 12);
    }

    /** error == null significa exito. */
    private static Map<String, Object> result(String error) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("success", error == null);
        if (error != null) {
            map.put("error", error);
        }
        return map;
    }

    private void sendJson(HttpExchange exchange, int statusCode, Map<String, Object> data) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        byte[] bytes = objectMapper.writeValueAsString(data).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
