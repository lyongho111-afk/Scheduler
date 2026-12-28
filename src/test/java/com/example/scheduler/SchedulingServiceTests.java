package com.example.scheduler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {
        "scheduler.admin.username=test-admin",
        "scheduler.admin.password=test-password-123",
        "scheduler.encryption.key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class SchedulingServiceTests {
    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    SchedulingService schedulingService;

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
    }

    @AfterEach
    void cleanDatabaseAfterTest() {
        clearDatabase();
    }

    @Test
    void respectsSixHourLimitIncludingRoomTransitions() {
        long hotel = createHotel();
        long team = createTeam(hotel);
        createWorker(team, "직원1", 20);
        createWorker(team, "직원2", 20);
        LocalDate date = LocalDate.of(2026, 12, 29);
        for (int room = 1; room <= 7; room++) addDailyRoom(hotel, date, room, 3, false);

        Map<String, Object> result = schedulingService.generate(date);

        assertEquals(7L, result.get("assigned"));
        assertEquals(0, result.get("unassigned"));
        var loads = jdbc.queryForList("""
                SELECT a.worker_id, SUM(a.estimated_minutes) + (COUNT(*) - 1) * 10 AS total_minutes
                FROM cleaning_assignments a JOIN daily_rooms d ON d.id = a.daily_room_id
                WHERE d.work_date = ? GROUP BY a.worker_id
                """, date);
        assertTrue(loads.size() >= 2);
        assertTrue(loads.stream().allMatch(row -> ((Number) row.get("TOTAL_MINUTES")).intValue() <= 360));
    }

    @Test
    void priorityRoomsAreAssignedBeforeRegularRooms() {
        long hotel = createHotel();
        long team = createTeam(hotel);
        long firstWorker = createWorker(team, "직원1", 1);
        createWorker(team, "직원2", 1);
        LocalDate date = LocalDate.of(2026, 12, 30);
        addDailyRoom(hotel, date, 101, 1, false);
        addDailyRoom(hotel, date, 102, 1, true);

        schedulingService.generate(date);

        Long priorityWorker = jdbc.queryForObject("""
                SELECT a.worker_id FROM cleaning_assignments a
                JOIN daily_rooms d ON d.id = a.daily_room_id
                JOIN hotel_rooms r ON r.id = d.room_id
                WHERE d.work_date = ? AND r.room_number = '102'
                """, Long.class, date);
        assertEquals(firstWorker, priorityWorker);
    }

    @Test
    void assignsCleaningRoomsToManagersAsWellAsCleaners() {
        long hotel = createHotel();
        long team = createTeam(hotel);
        jdbc.update("""
                INSERT INTO workers(team_id, name, role, max_daily_rooms)
                VALUES (?, '팀장', 'MANAGER', 8)
                """, team);
        long managerId = jdbc.queryForObject("SELECT id FROM workers WHERE name = '팀장'", Long.class);
        LocalDate date = LocalDate.of(2026, 12, 31);
        addDailyRoom(hotel, date, 1201, 1, false);

        Map<String, Object> result = schedulingService.generate(date);

        assertEquals(1L, result.get("assigned"));
        Long assignedWorker = jdbc.queryForObject("""
                SELECT a.worker_id FROM cleaning_assignments a
                JOIN daily_rooms d ON d.id = a.daily_room_id WHERE d.work_date = ?
                """, Long.class, date);
        assertEquals(managerId, assignedWorker);
    }

    @Test
    void limitsMonthlyWorkdaysToPreserveFourDaysOff() {
        long hotel = createHotel();
        long team = createTeam(hotel);
        long worker = createWorker(team, "직원1", 20);
        LocalDate date = LocalDate.of(2025, 2, 25);
        for (int day = 1; day <= 24; day++) {
            LocalDate previousDate = LocalDate.of(2025, 2, day);
            long dailyRoomId = addDailyRoom(hotel, previousDate, 100 + day, 1, false);
            jdbc.update("INSERT INTO cleaning_assignments(daily_room_id, worker_id, estimated_minutes) VALUES (?, ?, 20)",
                    dailyRoomId, worker);
        }
        addDailyRoom(hotel, date, 999, 1, false);

        Map<String, Object> result = schedulingService.generate(date);

        assertEquals(0L, result.get("assigned"));
        assertEquals(1, result.get("unassigned"));
    }

    private long createHotel() {
        jdbc.update("INSERT INTO hotels(name) VALUES ('테스트 호텔')");
        return jdbc.queryForObject("SELECT id FROM hotels WHERE name = '테스트 호텔'", Long.class);
    }

    private long createTeam(long hotelId) {
        jdbc.update("INSERT INTO cleaning_teams(name, hotel_id) VALUES ('테스트 팀', ?)", hotelId);
        return jdbc.queryForObject("SELECT id FROM cleaning_teams WHERE name = '테스트 팀'", Long.class);
    }

    private long createWorker(long teamId, String name, int maxRooms) {
        jdbc.update("""
                INSERT INTO workers(team_id, name, role, max_daily_rooms) VALUES (?, ?, 'CLEANER', ?)
                """, teamId, name, maxRooms);
        return jdbc.queryForObject("SELECT id FROM workers WHERE name = ?", Long.class, name);
    }

    private long addDailyRoom(long hotelId, LocalDate date, int number, int difficulty, boolean priority) {
        String roomNumber = Integer.toString(number);
        jdbc.update("""
                INSERT INTO hotel_rooms(hotel_id, floor_number, room_number, managed) VALUES (?, 1, ?, TRUE)
                """, hotelId, roomNumber);
        long roomId = jdbc.queryForObject("SELECT id FROM hotel_rooms WHERE hotel_id = ? AND room_number = ?",
                Long.class, hotelId, roomNumber);
        jdbc.update("""
                INSERT INTO daily_rooms(work_date, hotel_id, room_id, difficulty, priority) VALUES (?, ?, ?, ?, ?)
                """, date, hotelId, roomId, difficulty, priority);
        return jdbc.queryForObject("SELECT id FROM daily_rooms WHERE work_date = ? AND room_id = ?",
                Long.class, date, roomId);
    }
}
