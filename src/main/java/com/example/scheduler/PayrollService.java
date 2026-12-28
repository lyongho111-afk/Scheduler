package com.example.scheduler;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.Time;
import java.time.LocalDate;
import java.time.DateTimeException;
import java.time.YearMonth;
import java.util.*;

@Service
public class PayrollService {
    private final JdbcTemplate jdbc;
    private final SensitiveDataEncryption encryption;

    public PayrollService(JdbcTemplate jdbc, SensitiveDataEncryption encryption) {
        this.jdbc = jdbc;
        this.encryption = encryption;
    }

    @Transactional
    public Map<String, Object> generateMonthlyRecords(int year, int month) {
        YearMonth payrollMonth = parseMonth(year, month);
        LocalDate start = payrollMonth.atDay(1);
        LocalDate end = payrollMonth.plusMonths(1).atDay(1);
        List<Long> existing = jdbc.query("SELECT id FROM payroll_periods WHERE payroll_month = ?",
                (rs, rowNum) -> rs.getLong(1), start);
        long periodId;
        if (existing.isEmpty()) {
            jdbc.update("INSERT INTO payroll_periods(payroll_month) VALUES (?)", start);
            periodId = jdbc.queryForObject("SELECT id FROM payroll_periods WHERE payroll_month = ?",
                    Long.class, start);
        } else {
            periodId = existing.getFirst();
            jdbc.update("UPDATE payroll_periods SET generated_at = CURRENT_TIMESTAMP WHERE id = ?", periodId);
            jdbc.update("DELETE FROM payroll_monthly_records WHERE period_id = ?", periodId);
            jdbc.update("DELETE FROM payroll_daily_records WHERE period_id = ?", periodId);
        }

        List<Map<String, Object>> summaries = jdbc.queryForList("""
                SELECT w.id AS worker_id, w.employee_code, w.name AS worker_name,
                       COALESCE(w.bank_name, '') AS bank_name,
                       COALESCE(w.bank_account_number, '') AS bank_account_number,
                       COUNT(DISTINCT CASE WHEN cr.id IS NOT NULL THEN d.work_date END) AS work_days,
                       COUNT(cr.id) AS room_count,
                       SUM(CASE WHEN cr.difficulty = 1 THEN 1 ELSE 0 END) AS easy_room_count,
                       SUM(CASE WHEN cr.difficulty = 2 THEN 1 ELSE 0 END) AS medium_room_count,
                       SUM(CASE WHEN cr.difficulty = 3 THEN 1 ELSE 0 END) AS hard_room_count,
                       COALESCE(SUM(cr.duration_minutes), 0) AS total_minutes
                FROM workers w
                LEFT JOIN cleaning_assignments a ON a.worker_id = w.id
                LEFT JOIN daily_rooms d ON d.id = a.daily_room_id AND d.work_date >= ? AND d.work_date < ?
                LEFT JOIN cleaning_records cr ON cr.assignment_id = a.id AND d.id IS NOT NULL
                GROUP BY w.id, w.employee_code, w.name, w.bank_name, w.bank_account_number
                ORDER BY w.employee_code
                """, start, end);
        for (Map<String, Object> row : summaries) {
            jdbc.update("""
                    INSERT INTO payroll_monthly_records(period_id, worker_id, employee_code, worker_name,
                        bank_name, bank_account_number, work_days, room_count, easy_room_count,
                        medium_room_count, hard_room_count, total_minutes)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, periodId, row.get("WORKER_ID"), row.get("EMPLOYEE_CODE"),
                    row.get("WORKER_NAME"), row.get("BANK_NAME"),
                    encryption.encryptIfNeeded((String) row.get("BANK_ACCOUNT_NUMBER")),
                    row.get("WORK_DAYS"), row.get("ROOM_COUNT"), row.get("EASY_ROOM_COUNT"),
                    row.get("MEDIUM_ROOM_COUNT"), row.get("HARD_ROOM_COUNT"), row.get("TOTAL_MINUTES"));
        }

        List<Map<String, Object>> dailyRows = jdbc.queryForList("""
                SELECT cr.id AS cleaning_record_id, d.work_date, w.employee_code, w.name AS worker_name,
                       h.name AS hotel_name, r.room_number, cr.time_slot, cr.started_at, cr.completed_at,
                       cr.duration_minutes, cr.difficulty, cr.notes
                FROM cleaning_records cr
                JOIN cleaning_assignments a ON a.id = cr.assignment_id
                JOIN daily_rooms d ON d.id = a.daily_room_id
                JOIN workers w ON w.id = a.worker_id
                JOIN hotels h ON h.id = d.hotel_id
                JOIN hotel_rooms r ON r.id = d.room_id
                WHERE d.work_date >= ? AND d.work_date < ?
                ORDER BY d.work_date, w.employee_code, h.name, r.room_number
                """, start, end);
        Map<Long, List<String>> checkedAmenities = new HashMap<>();
        jdbc.query("""
                SELECT cra.record_id, cra.amenity_name
                FROM cleaning_record_amenities cra
                JOIN cleaning_records cr ON cr.id = cra.record_id
                JOIN cleaning_assignments a ON a.id = cr.assignment_id
                JOIN daily_rooms d ON d.id = a.daily_room_id
                WHERE d.work_date >= ? AND d.work_date < ? AND cra.checked = TRUE
                ORDER BY cra.record_id, cra.amenity_name
                """, rs -> {
            checkedAmenities.computeIfAbsent(rs.getLong("record_id"), ignored -> new ArrayList<>())
                    .add(rs.getString("amenity_name"));
        }, start, end);
        for (Map<String, Object> row : dailyRows) {
            long recordId = ((Number) row.get("CLEANING_RECORD_ID")).longValue();
            jdbc.update("""
                    INSERT INTO payroll_daily_records(period_id, cleaning_record_id, work_date, employee_code,
                        worker_name, hotel_name, room_number, time_slot, started_at, completed_at,
                        duration_minutes, difficulty, amenities, notes)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, periodId, recordId, row.get("WORK_DATE"), row.get("EMPLOYEE_CODE"),
                    row.get("WORKER_NAME"), row.get("HOTEL_NAME"), row.get("ROOM_NUMBER"),
                    row.get("TIME_SLOT"), row.get("STARTED_AT"), row.get("COMPLETED_AT"),
                    row.get("DURATION_MINUTES"), row.get("DIFFICULTY"),
                    String.join(", ", checkedAmenities.getOrDefault(recordId, List.of())), row.get("NOTES"));
        }

        return getMonthlyRecords(year, month);
    }

    public Map<String, Object> getMonthlyRecords(int year, int month) {
        LocalDate payrollMonth = parseMonth(year, month).atDay(1);
        List<Long> periodIds = jdbc.query("SELECT id FROM payroll_periods WHERE payroll_month = ?",
                (rs, rowNum) -> rs.getLong(1), payrollMonth);
        if (periodIds.isEmpty()) {
            return Map.of("year", year, "month", month, "generated", false,
                    "employeeCount", 0, "recordCount", 0, "summary", List.of(), "details", List.of());
        }
        Long periodId = periodIds.getFirst();
        List<Map<String, Object>> summaries = jdbc.queryForList("""
                SELECT employee_code AS employeeCode, worker_name AS workerName,
                       bank_name AS bankName, bank_account_number AS bankAccountNumber,
                       work_days AS workDays, room_count AS roomCount,
                       easy_room_count AS easyRoomCount, medium_room_count AS mediumRoomCount,
                       hard_room_count AS hardRoomCount, total_minutes AS totalMinutes
                FROM payroll_monthly_records WHERE period_id = ? ORDER BY employee_code
                """, periodId);
        summaries.forEach(row -> row.put("BANKACCOUNTNUMBER",
                encryption.decrypt((String) row.get("BANKACCOUNTNUMBER"))));
        List<Map<String, Object>> details = jdbc.queryForList("""
                SELECT work_date AS workDate, employee_code AS employeeCode, worker_name AS workerName,
                       hotel_name AS hotelName, room_number AS roomNumber, time_slot AS timeSlot,
                       started_at AS startedAt, completed_at AS completedAt,
                       duration_minutes AS durationMinutes, difficulty, amenities, notes
                FROM payroll_daily_records WHERE period_id = ?
                ORDER BY work_date, employee_code, hotel_name, room_number
                """, periodId);
        summaries.forEach(row -> row.put("BANK_ACCOUNT_NUMBER",
                encryption.decrypt((String) row.get("BANK_ACCOUNT_NUMBER"))));
        Object generatedAt = jdbc.queryForObject(
                "SELECT generated_at FROM payroll_periods WHERE id = ?", Object.class, periodId);
        return Map.of("year", year, "month", month, "generated", true, "generatedAt", generatedAt,
                "employeeCount", summaries.size(), "recordCount", details.size(),
                "summary", summaries, "details", details);
    }

    public byte[] exportMonthlyWorkbook(int year, int month) throws IOException {
        LocalDate payrollMonth = parseMonth(year, month).atDay(1);
        Long periodId = periodId(payrollMonth);
        List<Map<String, Object>> summaries = jdbc.queryForList("""
                SELECT employee_code, worker_name, bank_name, bank_account_number, work_days,
                       room_count, easy_room_count, medium_room_count, hard_room_count, total_minutes
                FROM payroll_monthly_records WHERE period_id = ? ORDER BY employee_code
                """, periodId);
        List<Map<String, Object>> details = jdbc.queryForList("""
                SELECT work_date, employee_code, worker_name, hotel_name, room_number, time_slot,
                       started_at, completed_at, duration_minutes, difficulty, amenities, notes
                FROM payroll_daily_records WHERE period_id = ?
                ORDER BY work_date, employee_code, hotel_name, room_number
                """, periodId);

        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            Sheet summarySheet = workbook.createSheet("월 급여 집계");
            writeHeader(summarySheet, new String[]{"직원 ID", "이름", "거래 은행", "급여 통장번호",
                    "근무일수", "총 객실", "쉬움", "보통", "어려움", "실제 청소시간(분)"});
            for (Map<String, Object> item : summaries) {
                Row row = summarySheet.createRow(summarySheet.getLastRowNum() + 1);
                set(row, 0, item.get("EMPLOYEE_CODE"));
                set(row, 1, item.get("WORKER_NAME"));
                set(row, 2, item.get("BANK_NAME"));
                set(row, 3, item.get("BANK_ACCOUNT_NUMBER"));
                set(row, 4, item.get("WORK_DAYS"));
                set(row, 5, item.get("ROOM_COUNT"));
                set(row, 6, item.get("EASY_ROOM_COUNT"));
                set(row, 7, item.get("MEDIUM_ROOM_COUNT"));
                set(row, 8, item.get("HARD_ROOM_COUNT"));
                set(row, 9, item.get("TOTAL_MINUTES"));
            }
            autosize(summarySheet, 10);

            Sheet detailSheet = workbook.createSheet("일별 청소 내역");
            writeHeader(detailSheet, new String[]{"날짜", "직원 ID", "이름", "호텔", "객실", "청소 시간대",
                    "시작 시각", "완료 시각", "소요 시간(분)", "난이도", "비치물품 체크", "특이사항"});
            for (Map<String, Object> item : details) {
                Row row = detailSheet.createRow(detailSheet.getLastRowNum() + 1);
                set(row, 0, item.get("WORK_DATE"));
                set(row, 1, item.get("EMPLOYEE_CODE"));
                set(row, 2, item.get("WORKER_NAME"));
                set(row, 3, item.get("HOTEL_NAME"));
                set(row, 4, item.get("ROOM_NUMBER"));
                set(row, 5, item.get("TIME_SLOT"));
                set(row, 6, item.get("STARTED_AT"));
                set(row, 7, item.get("COMPLETED_AT"));
                set(row, 8, item.get("DURATION_MINUTES"));
                set(row, 9, difficultyLabel(item.get("DIFFICULTY")));
                set(row, 10, item.get("AMENITIES"));
                set(row, 11, item.get("NOTES"));
            }
            autosize(detailSheet, 12);
            workbook.write(output);
            return output.toByteArray();
        }
    }

    private Long periodId(LocalDate month) {
        List<Long> ids = jdbc.query("SELECT id FROM payroll_periods WHERE payroll_month = ?",
                (rs, rowNum) -> rs.getLong(1), month);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "월별 기록이 없습니다. 먼저 월별 기록을 생성하세요.");
        }
        return ids.getFirst();
    }

    private static YearMonth parseMonth(int year, int month) {
        try {
            return YearMonth.of(year, month);
        } catch (DateTimeException exception) {
            throw new IllegalArgumentException("연도와 월을 확인하세요.");
        }
    }

    private static void writeHeader(Sheet sheet, String[] columns) {
        Row header = sheet.createRow(0);
        CellStyle style = sheet.getWorkbook().createCellStyle();
        Font font = sheet.getWorkbook().createFont();
        font.setBold(true);
        style.setFont(font);
        for (int i = 0; i < columns.length; i++) {
            Cell cell = header.createCell(i);
            cell.setCellValue(columns[i]);
            cell.setCellStyle(style);
        }
        sheet.createFreezePane(0, 1);
        sheet.setAutoFilter(new org.apache.poi.ss.util.CellRangeAddress(0, 0, 0, columns.length - 1));
    }

    private static void set(Row row, int column, Object value) {
        Cell cell = row.createCell(column);
        if (value == null) return;
        if (value instanceof Number number) {
            cell.setCellValue(number.doubleValue());
        } else if (value instanceof java.sql.Date date) {
            cell.setCellValue(date.toLocalDate().toString());
        } else if (value instanceof Time time) {
            cell.setCellValue(time.toLocalTime().toString());
        } else {
            cell.setCellValue(value.toString());
        }
    }

    private static void autosize(Sheet sheet, int columns) {
        for (int i = 0; i < columns; i++) {
            sheet.autoSizeColumn(i);
            sheet.setColumnWidth(i, Math.min(sheet.getColumnWidth(i) + 512, 12000));
        }
    }

    private static String difficultyLabel(Object difficulty) {
        return switch (((Number) difficulty).intValue()) {
            case 1 -> "쉬움";
            case 2 -> "보통";
            case 3 -> "어려움";
            default -> "미지정";
        };
    }
}
