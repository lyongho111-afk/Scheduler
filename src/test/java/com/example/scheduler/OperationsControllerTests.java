package com.example.scheduler;

import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {
        "scheduler.admin.username=test-admin",
        "scheduler.admin.password=test-password-123",
        "scheduler.encryption.key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class OperationsControllerTests {
    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    OperationsController controller;

    @BeforeEach
    void clearDatabase() {
        jdbc.update("DELETE FROM payroll_daily_records");
        jdbc.update("DELETE FROM payroll_monthly_records");
        jdbc.update("DELETE FROM payroll_periods");
        jdbc.update("DELETE FROM cleaning_record_amenities");
        jdbc.update("DELETE FROM cleaning_records");
        jdbc.update("DELETE FROM cleaning_assignments");
        jdbc.update("DELETE FROM daily_rooms");
        jdbc.update("DELETE FROM days_off");
        jdbc.update("DELETE FROM workers");
        jdbc.update("DELETE FROM hotel_rooms");
        jdbc.update("DELETE FROM cleaning_teams");
        jdbc.update("DELETE FROM hotels");
        jdbc.update("DELETE FROM amenity_items WHERE name IN ('테스트 면도기', '테스트 슬리퍼')");
    }

    @AfterEach
    void cleanDatabaseAfterTest() {
        clearDatabase();
    }

    @Test
    void reimportReplacesUnconfirmedRoomListForTheSelectedDate() throws IOException {
        createHotelAndCleaner();
        LocalDate date = LocalDate.of(2026, 12, 31);

        Map<String, Object> initial = controller.importRooms(date,
                upload(new String[][]{{"테스트 호텔", "10", "1001", "1", "아니오"},
                        {"테스트 호텔", "10", "1002", "2", "예"}}));
        Map<String, Object> replacement = controller.importRooms(date,
                upload(new String[][]{{"테스트 호텔", "11", "1101", "3", "예"}}));

        assertEquals(2, initial.get("imported"));
        assertEquals(1, replacement.get("imported"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM daily_rooms WHERE work_date = ?", Integer.class, date));
        assertEquals(3, jdbc.queryForObject("""
                SELECT d.difficulty FROM daily_rooms d
                JOIN hotel_rooms r ON r.id = d.room_id
                WHERE d.work_date = ? AND r.room_number = '1101'
                """, Integer.class, date));
    }

    @Test
    void refusesToChangeAListAfterAnEmployeeConfirmsAnAssignment() throws IOException {
        createHotelAndCleaner();
        LocalDate date = LocalDate.of(2026, 12, 31);
        controller.importRooms(date, upload(new String[][]{{"테스트 호텔", "10", "1001", "1", "아니오"}}));
        schedulingService.generate(date);
        jdbc.update("""
                UPDATE cleaning_assignments SET confirmed = TRUE
                WHERE daily_room_id IN (SELECT id FROM daily_rooms WHERE work_date = ?)
                """, date);

        assertThrows(IllegalArgumentException.class, () -> controller.importRooms(date,
                upload(new String[][]{{"테스트 호텔", "11", "1101", "3", "예"}})));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM daily_rooms WHERE work_date = ?", Integer.class, date));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM cleaning_assignments a
                JOIN daily_rooms d ON d.id = a.daily_room_id
                WHERE d.work_date = ? AND a.confirmed = TRUE
                """, Integer.class, date));
    }

    @Test
    void savesSelectedDefaultAmenities() {
        jdbc.update("DELETE FROM amenity_items WHERE name IN ('테스트 면도기', '테스트 슬리퍼')");
        jdbc.update("INSERT INTO amenity_items(name, active) VALUES ('테스트 면도기', TRUE)");
        jdbc.update("INSERT INTO amenity_items(name, active) VALUES ('테스트 슬리퍼', FALSE)");
        long razorId = jdbc.queryForObject(
                "SELECT id FROM amenity_items WHERE name = '테스트 면도기'", Long.class);
        long slipperId = jdbc.queryForObject(
                "SELECT id FROM amenity_items WHERE name = '테스트 슬리퍼'", Long.class);

        Map<String, Object> result = controller.setDefaultAmenities(
                new OperationsController.AmenityDefaultsInput(List.of(
                        new OperationsController.AmenityDefaultInput(razorId, false),
                        new OperationsController.AmenityDefaultInput(slipperId, true))));

        assertEquals(2, result.get("saved"));
        assertEquals(false, jdbc.queryForObject(
                "SELECT active FROM amenity_items WHERE id = ?", Boolean.class, razorId));
        assertEquals(true, jdbc.queryForObject(
                "SELECT active FROM amenity_items WHERE id = ?", Boolean.class, slipperId));
    }

    @Test
    void storesEmployeeProfileAndExportsMonthlyWorkSnapshot() throws IOException {
        jdbc.update("INSERT INTO hotels(name) VALUES ('급여 테스트 호텔')");
        long hotelId = jdbc.queryForObject("SELECT id FROM hotels WHERE name = '급여 테스트 호텔'", Long.class);
        Map<String, Object> team = controller.createTeam(
                new OperationsController.TeamInput("급여 테스트 팀", hotelId));
        long teamId = ((Number) team.get("id")).longValue();
        Map<String, Object> createdWorker = controller.createWorker(new OperationsController.WorkerInput(
                "EMP-200", "홍길동", "010-1234-5678", "테스트은행", "123-456-7890",
                32, "MALE", "서울시 테스트구", "worker@example.com", teamId, "CLEANER", 8));
        assertEquals("123-456-7890", createdWorker.get("bankAccountNumber"));
        String storedAccount = jdbc.queryForObject("""
                SELECT bank_account_number FROM workers WHERE employee_code = 'EMP-200'
                """, String.class);
        assertTrue(storedAccount.startsWith("enc:v1:"));
        LocalDate date = LocalDate.of(2026, 12, 12);
        controller.importRooms(date, upload(new String[][]{{"급여 테스트 호텔", "10", "1001", "2", "아니오"}}));
        schedulingService.generate(date);
        long assignmentId = jdbc.queryForObject("""
                SELECT a.id FROM cleaning_assignments a
                JOIN daily_rooms d ON d.id = a.daily_room_id WHERE d.work_date = ?
                """, Long.class, date);
        controller.saveCleaningRecord(assignmentId, new OperationsController.CleaningRecordInput(
                "오전", LocalTime.of(9, 0), LocalTime.of(9, 45), 2,
                "비품 추가 요청", Map.of("타월", true, "샴푸", true)));

        Map<String, Object> payroll = controller.generatePayroll(2026, 12);

        assertEquals(1, payroll.get("employeeCount"));
        assertEquals(1, payroll.get("recordCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> summaries = (List<Map<String, Object>>) payroll.get("summary");
        assertEquals("EMP-200", summaries.getFirst().get("EMPLOYEECODE"));
        assertEquals("123-456-7890", summaries.getFirst().get("BANKACCOUNTNUMBER"));
        assertEquals(45, summaries.getFirst().get("TOTALMINUTES"));

        byte[] exported = payrollService.exportMonthlyWorkbook(2026, 12);
        try (Workbook workbook = WorkbookFactory.create(new java.io.ByteArrayInputStream(exported))) {
            assertEquals(2, workbook.getNumberOfSheets());
            assertEquals("급여 통장번호", workbook.getSheetAt(0).getRow(0).getCell(3).getStringCellValue());
            assertEquals("홍길동", workbook.getSheetAt(0).getRow(1).getCell(1).getStringCellValue());
            assertEquals("비품 추가 요청", workbook.getSheetAt(1).getRow(1).getCell(11).getStringCellValue());
        }
    }

    @Autowired
    SchedulingService schedulingService;

    @Autowired
    PayrollService payrollService;

    private long createHotelAndCleaner() {
        jdbc.update("INSERT INTO hotels(name) VALUES ('테스트 호텔')");
        long hotel = jdbc.queryForObject("SELECT id FROM hotels WHERE name = '테스트 호텔'", Long.class);
        jdbc.update("INSERT INTO cleaning_teams(name, hotel_id) VALUES ('테스트 팀', ?)", hotel);
        long team = jdbc.queryForObject("SELECT id FROM cleaning_teams WHERE name = '테스트 팀'", Long.class);
        jdbc.update("""
                INSERT INTO workers(team_id, name, role, max_daily_rooms) VALUES (?, '테스터', 'CLEANER', 8)
                """, team);
        return jdbc.queryForObject("SELECT id FROM workers WHERE name = '테스터'", Long.class);
    }

    private static MockMultipartFile upload(String[][] rows) throws IOException {
        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("객실 목록");
            String[] headers = {"호텔", "층", "객실번호", "난이도", "우선순위"};
            var header = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) header.createCell(i).setCellValue(headers[i]);
            for (int row = 0; row < rows.length; row++) {
                var cells = sheet.createRow(row + 1);
                for (int column = 0; column < rows[row].length; column++) {
                    cells.createCell(column).setCellValue(rows[row][column]);
                }
            }
            workbook.write(output);
            return new MockMultipartFile("file", "rooms.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", output.toByteArray());
        }
    }
}
