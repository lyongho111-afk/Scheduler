package com.example.scheduler;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

@Service
public class SchedulingService {
    private static final int MAX_DAILY_MINUTES = 6 * 60;
    private static final int MOVEMENT_MINUTES = 10;

    private final JdbcTemplate jdbc;
    private final Map<Integer, Integer> cleaningMinutes;

    public SchedulingService(
            JdbcTemplate jdbc,
            @Value("${scheduler.cleaning-minutes.easy:20}") int easyMinutes,
            @Value("${scheduler.cleaning-minutes.medium:35}") int mediumMinutes,
            @Value("${scheduler.cleaning-minutes.hard:50}") int hardMinutes) {
        this.jdbc = jdbc;
        this.cleaningMinutes = Map.of(1, easyMinutes, 2, mediumMinutes, 3, hardMinutes);
        if (cleaningMinutes.values().stream().anyMatch(minutes -> minutes < 1)) {
            throw new IllegalArgumentException("난이도별 청소 시간은 1분 이상이어야 합니다.");
        }
    }

    @Transactional
    public Map<String, Object> generate(LocalDate date) {
        Objects.requireNonNull(date, "스케줄 날짜를 입력하세요.");
        List<WorkRoom> rooms = jdbc.query("""
                SELECT d.id, d.hotel_id, h.name AS hotel_name, r.floor_number,
                       r.room_number, d.difficulty, d.priority
                FROM daily_rooms d
                JOIN hotels h ON h.id = d.hotel_id
                JOIN hotel_rooms r ON r.id = d.room_id
                WHERE d.work_date = ? AND r.managed = TRUE AND h.active = TRUE
                ORDER BY d.priority DESC, d.difficulty DESC, r.floor_number, r.room_number
                """, (rs, rowNum) -> new WorkRoom(
                rs.getLong("id"), rs.getLong("hotel_id"), rs.getString("hotel_name"),
                rs.getInt("floor_number"), rs.getString("room_number"),
                rs.getInt("difficulty"), rs.getBoolean("priority")), date);

        if (rooms.isEmpty()) {
            throw new IllegalArgumentException("선택한 날짜에 배정할 관리 객실이 없습니다. 엑셀을 먼저 가져오세요.");
        }
        Integer confirmed = jdbc.queryForObject("""
                SELECT COUNT(*) FROM cleaning_assignments a
                JOIN daily_rooms d ON d.id = a.daily_room_id
                WHERE d.work_date = ? AND a.confirmed = TRUE
                """, Integer.class, date);
        if (confirmed != null && confirmed > 0) {
            throw new IllegalArgumentException("직원이 확인한 배정이 있어 다시 생성할 수 없습니다.");
        }
        jdbc.update("""
                DELETE FROM cleaning_assignments WHERE daily_room_id IN
                (SELECT id FROM daily_rooms WHERE work_date = ?)
                """, date);

        List<WorkerLoad> workers = loadWorkers(date);
        YearMonth month = YearMonth.from(date);
        int maxWorkDays = month.lengthOfMonth() - 4;
        List<Map<String, Object>> unassigned = new ArrayList<>();

        for (WorkRoom room : rooms) {
            int duration = cleaningMinutes.get(room.difficulty());
            List<WorkerLoad> eligible = workers.stream()
                    .filter(worker -> worker.hotelId == room.hotelId)
                    .filter(worker -> !worker.daysOff.contains(date))
                    .filter(worker -> worker.monthWorkDays.size() < maxWorkDays)
                    .filter(worker -> worker.dayRoomCount < worker.maxDailyRooms)
                    .filter(worker -> worker.dayMinutes + duration
                            + (worker.dayRoomCount == 0 ? 0 : MOVEMENT_MINUTES) <= MAX_DAILY_MINUTES)
                    .sorted(Comparator
                            .comparing((WorkerLoad worker) -> !worker.dayFloors.contains(room.floor))
                            .thenComparingInt(worker -> worker.monthMinutes)
                            .thenComparingInt(worker -> worker.monthRoomCount)
                            .thenComparingInt(worker -> worker.dayMinutes)
                            .thenComparingLong(worker -> worker.id))
                    .toList();

            if (eligible.isEmpty()) {
                unassigned.add(Map.of(
                        "hotel", room.hotelName, "floor", room.floor, "roomNumber", room.roomNumber,
                        "reason", noWorkerReason(workers, room, date, maxWorkDays, duration)));
                continue;
            }

            WorkerLoad chosen = eligible.getFirst();
            jdbc.update("""
                    INSERT INTO cleaning_assignments(daily_room_id, worker_id, estimated_minutes)
                    VALUES (?, ?, ?)
                    """, room.id, chosen.id, duration);
            chosen.dayRoomCount++;
            chosen.dayMinutes += duration + (chosen.dayRoomCount == 1 ? 0 : MOVEMENT_MINUTES);
            chosen.dayFloors.add(room.floor);
            chosen.monthMinutes += duration + (chosen.dayRoomCount == 0 ? 0 : MOVEMENT_MINUTES);
            chosen.monthRoomCount++;
            chosen.monthWorkDays.add(date);
        }

        List<Map<String, Object>> assignments = getSchedule(date);
        long assigned = assignments.stream().filter(row -> row.get("assignmentId") != null).count();
        return Map.of("date", date, "assigned", assigned, "unassigned", unassigned.size(),
                "assignments", assignments, "unassignedRooms", unassigned);
    }

    public List<Map<String, Object>> getSchedule(LocalDate date) {
        return jdbc.queryForList("""
                SELECT a.id AS assignmentId, d.id AS dailyRoomId, d.work_date AS workDate,
                       h.name AS hotelName, r.floor_number AS floor, r.room_number AS roomNumber,
                       d.difficulty, d.priority, a.estimated_minutes AS estimatedMinutes,
                       a.confirmed, w.id AS workerId, w.name AS workerName,
                       t.name AS teamName
                FROM daily_rooms d
                JOIN hotels h ON h.id = d.hotel_id
                JOIN hotel_rooms r ON r.id = d.room_id
                LEFT JOIN cleaning_assignments a ON a.daily_room_id = d.id
                LEFT JOIN workers w ON w.id = a.worker_id
                LEFT JOIN cleaning_teams t ON t.id = w.team_id
                WHERE d.work_date = ? AND r.managed = TRUE AND h.active = TRUE
                ORDER BY d.priority DESC, h.name, r.floor_number, r.room_number
                """, date);
    }

    private List<WorkerLoad> loadWorkers(LocalDate scheduleDate) {
        List<WorkerLoad> workers = jdbc.query("""
                SELECT w.id, w.name, w.max_daily_rooms, t.hotel_id
                FROM workers w
                JOIN cleaning_teams t ON t.id = w.team_id
                JOIN hotels h ON h.id = t.hotel_id
                WHERE w.active = TRUE AND w.`role` IN ('MANAGER', 'CLEANER')
                    AND t.active = TRUE AND h.active = TRUE
                ORDER BY w.id
                """, (rs, rowNum) -> new WorkerLoad(
                rs.getLong("id"), rs.getString("name"), rs.getInt("max_daily_rooms"),
                rs.getLong("hotel_id")));

        Map<Long, WorkerLoad> byId = new HashMap<>();
        workers.forEach(worker -> byId.put(worker.id, worker));
        LocalDate monthStart = scheduleDate.withDayOfMonth(1);
        LocalDate nextMonthStart = monthStart.plusMonths(1);
        jdbc.query("""
                SELECT a.worker_id, SUM(a.estimated_minutes) + (COUNT(*) - COUNT(DISTINCT d.work_date))
                       * 10 AS minutes, COUNT(*) AS room_count
                FROM cleaning_assignments a
                JOIN daily_rooms d ON d.id = a.daily_room_id
                WHERE d.work_date >= ? AND d.work_date < ?
                GROUP BY a.worker_id
                """, rs -> {
            WorkerLoad worker = byId.get(rs.getLong("worker_id"));
            if (worker != null) {
                worker.monthMinutes = rs.getInt("minutes");
                worker.monthRoomCount = rs.getInt("room_count");
            }
        }, monthStart, nextMonthStart);

        jdbc.query("""
                SELECT DISTINCT a.worker_id, d.work_date FROM cleaning_assignments a
                JOIN daily_rooms d ON d.id = a.daily_room_id
                WHERE d.work_date >= ? AND d.work_date < ?
                """, rs -> {
            WorkerLoad worker = byId.get(rs.getLong("worker_id"));
            if (worker != null) worker.monthWorkDays.add(rs.getDate("work_date").toLocalDate());
        }, monthStart, nextMonthStart);

        jdbc.query("SELECT worker_id, off_date FROM days_off WHERE off_date >= ? AND off_date < ?",
                rs -> {
                    WorkerLoad worker = byId.get(rs.getLong("worker_id"));
                    if (worker != null) worker.daysOff.add(rs.getDate("off_date").toLocalDate());
                }, monthStart, nextMonthStart);
        return workers;
    }

    private String noWorkerReason(List<WorkerLoad> workers, WorkRoom room, LocalDate date,
                                  int maxWorkDays, int duration) {
        List<WorkerLoad> hotelWorkers = workers.stream()
                .filter(worker -> worker.hotelId == room.hotelId).toList();
        if (hotelWorkers.isEmpty()) return "이 호텔에 활성화된 배정 대상 직원이 없습니다.";
        if (hotelWorkers.stream().allMatch(worker -> worker.daysOff.contains(date))) return "등록된 휴무일입니다.";
        if (hotelWorkers.stream().allMatch(worker -> worker.monthWorkDays.size() >= maxWorkDays)) {
            return "월 4일 이상 휴무 기준에 따른 배정 한도에 도달했습니다.";
        }
        if (hotelWorkers.stream().allMatch(worker -> worker.dayRoomCount >= worker.maxDailyRooms)) {
            return "모든 청소원이 일일 최대 객실 수에 도달했습니다.";
        }
        if (hotelWorkers.stream().allMatch(worker ->
                worker.dayMinutes + duration + (worker.dayRoomCount == 0 ? 0 : MOVEMENT_MINUTES)
                        > MAX_DAILY_MINUTES)) {
            return "이 객실을 추가하면 1인 최대 6시간을 초과합니다.";
        }
        return "배정 가능한 청소원을 찾지 못했습니다.";
    }

    private static final class WorkerLoad {
        private final long id;
        private final String name;
        private final int maxDailyRooms;
        private final long hotelId;
        private final Set<LocalDate> daysOff = new HashSet<>();
        private final Set<Integer> dayFloors = new HashSet<>();
        private int monthMinutes;
        private int monthRoomCount;
        private int dayMinutes;
        private int dayRoomCount;

        private WorkerLoad(long id, String name, int maxDailyRooms, long hotelId) {
            this.id = id;
            this.name = name;
            this.maxDailyRooms = maxDailyRooms;
            this.hotelId = hotelId;
        }

        private Set<LocalDate> monthWorkDays = new HashSet<>();
    }

    private record WorkRoom(long id, long hotelId, String hotelName, int floor, String roomNumber,
                            int difficulty, boolean priority) {}
}
