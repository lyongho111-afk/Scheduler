package com.example.scheduler;

import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.web.csrf.CsrfToken;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Duration;
import java.util.*;

@RestController
@RequestMapping("/api")
public class OperationsController {
    private final JdbcTemplate jdbc;
    private final SchedulingService schedulingService;
    private final PayrollService payrollService;
    private final SensitiveDataEncryption encryption;
    private final int easyMinutes;
    private final int mediumMinutes;
    private final int hardMinutes;

    public OperationsController(JdbcTemplate jdbc, SchedulingService schedulingService, PayrollService payrollService,
                                SensitiveDataEncryption encryption,
                                @Value("${scheduler.cleaning-minutes.easy:20}") int easyMinutes,
                                @Value("${scheduler.cleaning-minutes.medium:35}") int mediumMinutes,
                                @Value("${scheduler.cleaning-minutes.hard:50}") int hardMinutes) {
        this.jdbc = jdbc;
        this.schedulingService = schedulingService;
        this.payrollService = payrollService;
        this.encryption = encryption;
        this.easyMinutes = easyMinutes;
        this.mediumMinutes = mediumMinutes;
        this.hardMinutes = hardMinutes;
    }

    @GetMapping("/csrf")
    public Map<String, String> csrf(CsrfToken csrfToken) {
        return Map.of("headerName", csrfToken.getHeaderName(), "token", csrfToken.getToken());
    }

    @GetMapping("/hotels")
    public List<Map<String, Object>> hotels() {
        return jdbc.queryForList("SELECT * FROM hotels ORDER BY name");
    }

    @GetMapping("/settings")
    public Map<String, Integer> settings() {
        return Map.of("easyMinutes", easyMinutes, "mediumMinutes", mediumMinutes, "hardMinutes", hardMinutes,
                "movementMinutes", 10, "maxDailyMinutes", 360, "minimumMonthlyDaysOff", 4);
    }

    @PostMapping("/hotels")
    public Map<String, Object> createHotel(@RequestBody HotelInput input) {
        String name = required(input.name(), "호텔 이름");
        long id = insert("INSERT INTO hotels(name, address) VALUES (?, ?)",
                name, Optional.ofNullable(input.address()).orElse(""));
        return jdbc.queryForMap("SELECT * FROM hotels WHERE id = ?", id);
    }

    @PatchMapping("/hotels/{hotelId}/active")
    public Map<String, Object> setHotelActive(@PathVariable long hotelId, @RequestBody ActiveInput input) {
        return updateStatus("hotels", hotelId, input.active(), "호텔");
    }

    @GetMapping("/teams")
    public List<Map<String, Object>> teams() {
        return jdbc.queryForList("""
                SELECT t.id, t.name, t.hotel_id AS hotelId, h.name AS hotelName, t.active,
                       (SELECT w.name FROM workers w WHERE w.team_id = t.id AND w.`role` = 'MANAGER'
                        ORDER BY w.id LIMIT 1) AS managerName
                FROM cleaning_teams t JOIN hotels h ON h.id = t.hotel_id ORDER BY h.name, t.name
                """);
    }

    @PostMapping("/teams")
    public Map<String, Object> createTeam(@RequestBody TeamInput input) {
        long hotelId = input.hotelId();
        requireExists("hotels", hotelId, "호텔");
        long id = insert("INSERT INTO cleaning_teams(name, hotel_id) VALUES (?, ?)",
                required(input.name(), "팀 이름"), hotelId);
        return jdbc.queryForMap("SELECT * FROM cleaning_teams WHERE id = ?", id);
    }

    @PatchMapping("/teams/{teamId}/active")
    public Map<String, Object> setTeamActive(@PathVariable long teamId, @RequestBody ActiveInput input) {
        return updateStatus("cleaning_teams", teamId, input.active(), "팀");
    }

    @GetMapping("/workers")
    public List<Map<String, Object>> workers() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT w.id, w.employee_code AS employeeCode, w.name, w.phone_number AS phoneNumber,
                       w.bank_name AS bankName, w.bank_account_number AS bankAccountNumber,
                       w.age, w.gender, w.home_address AS address, w.email,
                       w.`role`, w.max_daily_rooms AS maxDailyRooms, w.active,
                       w.team_id AS teamId, t.name AS teamName, t.hotel_id AS hotelId, h.name AS hotelName
                FROM workers w JOIN cleaning_teams t ON t.id = w.team_id
                JOIN hotels h ON h.id = t.hotel_id ORDER BY h.name, t.name, w.`role`, w.name
                """);
        rows.forEach(row -> row.put("BANKACCOUNTNUMBER",
                encryption.decrypt((String) row.get("BANKACCOUNTNUMBER"))));
        return rows;
    }

    @PostMapping("/workers")
    public Map<String, Object> createWorker(@RequestBody WorkerInput input) {
        validateWorker(input);
        requireExists("cleaning_teams", input.teamId(), "팀");
        String role = Optional.ofNullable(input.role()).map(String::trim).orElse("CLEANER").toUpperCase(Locale.ROOT);
        if (!Set.of("MANAGER", "CLEANER").contains(role)) {
            throw new IllegalArgumentException("직원 역할은 MANAGER 또는 CLEANER여야 합니다.");
        }
        int maxRooms = input.maxDailyRooms() == null ? 8 : input.maxDailyRooms();
        if (maxRooms < 1) {
            throw new IllegalArgumentException("하루 최대 객실 수는 1 이상이어야 합니다.");
        }
        long id = insert("""
                INSERT INTO workers(team_id, employee_code, name, phone_number, bank_name,
                    bank_account_number, age, gender, home_address, email, `role`, max_daily_rooms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, input.teamId(), input.employeeCode().trim(), input.name().trim(),
                input.phoneNumber().trim(), input.bankName().trim(), encryption.encrypt(input.bankAccountNumber().trim()),
                input.age(), input.gender().trim().toUpperCase(Locale.ROOT), input.address().trim(),
                input.email().trim(), role, maxRooms);
        return workerById(id);
    }

    @PutMapping("/workers/{workerId}")
    public Map<String, Object> updateWorker(@PathVariable long workerId, @RequestBody WorkerInput input) {
        validateWorker(input);
        requireExists("workers", workerId, "직원");
        requireExists("cleaning_teams", input.teamId(), "팀");
        String role = Optional.ofNullable(input.role()).map(String::trim).orElse("CLEANER").toUpperCase(Locale.ROOT);
        if (!Set.of("MANAGER", "CLEANER").contains(role)) {
            throw new IllegalArgumentException("직원 역할은 MANAGER 또는 CLEANER여야 합니다.");
        }
        int maxRooms = input.maxDailyRooms() == null ? 8 : input.maxDailyRooms();
        if (maxRooms < 1) throw new IllegalArgumentException("하루 최대 객실 수는 1 이상이어야 합니다.");
        jdbc.update("""
                UPDATE workers SET team_id = ?, employee_code = ?, name = ?, phone_number = ?,
                    bank_name = ?, bank_account_number = ?, age = ?, gender = ?, home_address = ?,
                    email = ?, `role` = ?, max_daily_rooms = ? WHERE id = ?
                """, input.teamId(), input.employeeCode().trim(), input.name().trim(),
                input.phoneNumber().trim(), input.bankName().trim(), encryption.encrypt(input.bankAccountNumber().trim()),
                input.age(), input.gender().trim().toUpperCase(Locale.ROOT), input.address().trim(),
                input.email().trim(), role, maxRooms, workerId);
        return workerById(workerId);
    }

    @PatchMapping("/workers/{workerId}/active")
    public Map<String, Object> setWorkerActive(@PathVariable long workerId, @RequestBody ActiveInput input) {
        return updateStatus("workers", workerId, input.active(), "직원");
    }

    @GetMapping("/amenities")
    public List<Map<String, Object>> amenities() {
        return jdbc.queryForList("SELECT id, name, active FROM amenity_items ORDER BY id");
    }

    @PostMapping("/amenities")
    public Map<String, Object> createAmenity(@RequestBody AmenityInput input) {
        long id = insert("INSERT INTO amenity_items(name) VALUES (?)", required(input.name(), "비치 물품 이름"));
        return jdbc.queryForMap("SELECT id, name, active FROM amenity_items WHERE id = ?", id);
    }

    @PatchMapping("/amenities/{amenityId}/active")
    public Map<String, Object> setAmenityActive(@PathVariable long amenityId,
                                                @RequestBody ActiveInput input) {
        return updateStatus("amenity_items", amenityId, input.active(), "비치 물품");
    }

    @PutMapping("/amenities/defaults")
    @Transactional
    public Map<String, Object> setDefaultAmenities(@RequestBody AmenityDefaultsInput input) {
        if (input.items() == null) throw new IllegalArgumentException("비치 물품 선택 목록을 입력하세요.");
        Set<Long> ids = new HashSet<>();
        for (AmenityDefaultInput item : input.items()) {
            if (item.id() == null) throw new IllegalArgumentException("비치 물품 ID가 필요합니다.");
            if (!ids.add(item.id())) throw new IllegalArgumentException("중복된 비치 물품이 있습니다.");
            requireExists("amenity_items", item.id(), "비치 물품");
            jdbc.update("UPDATE amenity_items SET active = ? WHERE id = ?", Boolean.TRUE.equals(item.active()), item.id());
        }
        return Map.of("saved", ids.size());
    }

    @GetMapping("/rooms")
    public List<Map<String, Object>> rooms(@RequestParam(required = false) Long hotelId) {
        String sql = """
                SELECT r.id, r.hotel_id AS hotelId, h.name AS hotelName, r.floor_number AS floor,
                       r.room_number AS roomNumber, r.managed
                FROM hotel_rooms r JOIN hotels h ON h.id = r.hotel_id
                """ + (hotelId == null ? " ORDER BY h.name, r.floor_number, r.room_number"
                : " WHERE r.hotel_id = ? ORDER BY r.floor_number, r.room_number");
        return hotelId == null ? jdbc.queryForList(sql) : jdbc.queryForList(sql, hotelId);
    }

    @PostMapping("/rooms")
    public Map<String, Object> createRoom(@RequestBody RoomInput input) {
        requireExists("hotels", input.hotelId(), "호텔");
        if (input.floor() < 1 || input.floor() > 100) {
            throw new IllegalArgumentException("층은 1~100 사이여야 합니다.");
        }
        long id = insert("""
                INSERT INTO hotel_rooms(hotel_id, floor_number, room_number, managed) VALUES (?, ?, ?, ?)
                """, input.hotelId(), input.floor(), required(input.roomNumber(), "객실 번호"),
                input.managed() == null || input.managed());
        return jdbc.queryForMap("SELECT * FROM hotel_rooms WHERE id = ?", id);
    }

    @PatchMapping("/rooms/{roomId}/managed")
    public Map<String, Object> setRoomManaged(@PathVariable long roomId, @RequestBody ManagedInput input) {
        if (input.managed() == null) throw new IllegalArgumentException("관리 여부를 입력하세요.");
        if (jdbc.update("UPDATE hotel_rooms SET managed = ? WHERE id = ?", input.managed(), roomId) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "객실을 찾을 수 없습니다.");
        }
        return jdbc.queryForMap("SELECT id, managed FROM hotel_rooms WHERE id = ?", roomId);
    }

    @PostMapping("/workers/{workerId}/days-off")
    public Map<String, Object> addDayOff(@PathVariable long workerId, @RequestBody DayOffInput input) {
        requireExists("workers", workerId, "직원");
        LocalDate date = Objects.requireNonNull(input.date(), "휴무일을 입력하세요.");
        jdbc.update("INSERT INTO days_off(worker_id, off_date) VALUES (?, ?)", workerId, date);
        return Map.of("workerId", workerId, "date", date);
    }

    @GetMapping("/workers/{workerId}/days-off")
    public List<Map<String, Object>> daysOff(@PathVariable long workerId,
                                             @RequestParam(required = false) Integer year,
                                             @RequestParam(required = false) Integer month) {
        requireExists("workers", workerId, "직원");
        if (year == null || month == null) {
            return jdbc.queryForList("SELECT off_date AS date FROM days_off WHERE worker_id = ? ORDER BY off_date",
                    workerId);
        }
        return jdbc.queryForList("""
                SELECT off_date AS date FROM days_off
                WHERE worker_id = ? AND EXTRACT(YEAR FROM off_date) = ? AND EXTRACT(MONTH FROM off_date) = ?
                ORDER BY off_date
                """, workerId, year, month);
    }

    @GetMapping("/schedules/template")
    public ResponseEntity<byte[]> roomImportTemplate() throws IOException {
        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("객실 목록");
            Row header = sheet.createRow(0);
            String[] columns = {"호텔", "층", "객실번호", "난이도", "우선순위"};
            for (int i = 0; i < columns.length; i++) {
                header.createCell(i).setCellValue(columns[i]);
                sheet.setColumnWidth(i, 18 * 256);
            }
            workbook.write(output);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"room-import-template.xlsx\"")
                    .body(output.toByteArray());
        }
    }

    @PostMapping("/schedules/import")
    @Transactional
    public Map<String, Object> importRooms(@RequestParam LocalDate date, @RequestParam("file") MultipartFile file) {
        if (file.isEmpty()) {
            throw new IllegalArgumentException("엑셀 파일이 비어 있습니다.");
        }
        try (Workbook workbook = WorkbookFactory.create(file.getInputStream())) {
            if (workbook.getNumberOfSheets() == 0) {
                throw new IllegalArgumentException("엑셀 파일에 시트가 없습니다.");
            }
            var sheet = workbook.getSheetAt(0);
            Row header = sheet.getRow(sheet.getFirstRowNum());
            if (header == null) {
                throw new IllegalArgumentException("첫 행에 열 제목을 입력하세요.");
            }
            DataFormatter formatter = new DataFormatter();
            Map<String, Integer> columns = new HashMap<>();
            for (int i = 0; i < header.getLastCellNum(); i++) {
                String key = normalizeHeader(formatter.formatCellValue(header.getCell(i)));
                if (!key.isBlank()) columns.put(key, i);
            }
            int hotelCol = column(columns, "hotel", "호텔");
            int floorCol = column(columns, "floor", "층");
            int roomCol = column(columns, "roomnumber", "room", "객실번호", "호실");
            int difficultyCol = column(columns, "difficulty", "난이도");
            int priorityCol = optionalColumn(columns, "priority", "우선", "우선순위");
            int imported = 0;
            List<String> errors = new ArrayList<>();
            Set<Long> importedRoomIds = new HashSet<>();

            Integer confirmed = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM cleaning_assignments a
                    JOIN daily_rooms d ON d.id = a.daily_room_id
                    WHERE d.work_date = ? AND a.confirmed = TRUE
                    """, Integer.class, date);
            if (confirmed != null && confirmed > 0) {
                throw new IllegalArgumentException("직원이 확인한 배정이 있어 해당 날짜의 객실 목록을 변경할 수 없습니다.");
            }

            for (int rowIndex = header.getRowNum() + 1; rowIndex <= sheet.getLastRowNum(); rowIndex++) {
                Row row = sheet.getRow(rowIndex);
                if (row == null) continue;
                try {
                    String hotelName = cell(formatter, row, hotelCol);
                    String roomNumber = cell(formatter, row, roomCol);
                    if (hotelName.isBlank() && roomNumber.isBlank()) continue;
                    long hotelId = jdbc.queryForObject("SELECT id FROM hotels WHERE LOWER(name) = LOWER(?)",
                            Long.class, hotelName);
                    int floor = Integer.parseInt(cell(formatter, row, floorCol));
                    if (floor < 1 || floor > 100) throw new IllegalArgumentException("층은 1~100 사이여야 합니다.");
                    int difficulty = parseDifficulty(cell(formatter, row, difficultyCol));
                    boolean priority = priorityCol >= 0 && parseBoolean(cell(formatter, row, priorityCol));
                    Long roomId = findRoom(hotelId, roomNumber);
                    if (roomId == null) {
                        roomId = insert("""
                                INSERT INTO hotel_rooms(hotel_id, floor_number, room_number, managed)
                                VALUES (?, ?, ?, TRUE)
                                """, hotelId, floor, roomNumber);
                    } else {
                        jdbc.update("UPDATE hotel_rooms SET floor_number = ?, managed = TRUE WHERE id = ?",
                                floor, roomId);
                    }
                    if (!importedRoomIds.add(roomId)) {
                        errors.add("행 " + (rowIndex + 1) + ": 같은 객실이 파일에 중복되어 있습니다: " + roomNumber);
                        continue;
                    }
                    jdbc.update("""
                            DELETE FROM cleaning_assignments
                            WHERE daily_room_id = (SELECT id FROM daily_rooms WHERE work_date = ? AND room_id = ?)
                            """, date, roomId);
                    jdbc.update("""
                            INSERT INTO daily_rooms(work_date, hotel_id, room_id, difficulty, priority)
                            VALUES (?, ?, ?, ?, ?)
                            ON DUPLICATE KEY UPDATE hotel_id = VALUES(hotel_id),
                                difficulty = VALUES(difficulty), priority = VALUES(priority)
                            """, date, hotelId, roomId, difficulty, priority);
                    imported++;
                } catch (EmptyResultDataAccessException ex) {
                    errors.add("행 " + (rowIndex + 1) + ": 호텔을 찾을 수 없습니다: "
                            + cell(formatter, row, hotelCol));
                } catch (IllegalArgumentException ex) {
                    errors.add("행 " + (rowIndex + 1) + ": " + safeMessage(ex));
                }
            }
            if (imported == 0) {
                String detail = errors.isEmpty() ? "" : " " + String.join("; ", errors);
                throw new IllegalArgumentException("가져온 객실이 없습니다." + detail);
            }
            if (errors.isEmpty()) {
                List<Map<String, Object>> existingRooms = jdbc.queryForList(
                        "SELECT id, room_id FROM daily_rooms WHERE work_date = ?", date);
                for (Map<String, Object> existing : existingRooms) {
                    if (!importedRoomIds.contains(((Number) existing.get("ROOM_ID")).longValue())) {
                        long dailyRoomId = ((Number) existing.get("ID")).longValue();
                        jdbc.update("DELETE FROM cleaning_assignments WHERE daily_room_id = ?", dailyRoomId);
                        jdbc.update("DELETE FROM daily_rooms WHERE id = ?", dailyRoomId);
                    }
                }
            }
            return Map.of("date", date, "imported", imported, "errors", errors);
        } catch (IOException ex) {
            throw new IllegalArgumentException("엑셀 파일을 읽지 못했습니다: " + safeMessage(ex));
        }
    }

    @GetMapping("/schedules")
    public List<Map<String, Object>> schedule(@RequestParam LocalDate date) {
        return schedulingService.getSchedule(date);
    }

    @PostMapping("/schedules/generate")
    public Map<String, Object> generate(@RequestParam LocalDate date) {
        return schedulingService.generate(date);
    }

    @PostMapping("/schedules/{assignmentId}/confirm")
    public Map<String, Object> confirm(@PathVariable long assignmentId) {
        if (jdbc.update("UPDATE cleaning_assignments SET confirmed = TRUE WHERE id = ?", assignmentId) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "배정 정보를 찾을 수 없습니다.");
        }
        return jdbc.queryForMap("""
                SELECT a.id, a.confirmed FROM cleaning_assignments a WHERE a.id = ?
                """, assignmentId);
    }

    @GetMapping("/cleaning-records")
    public List<Map<String, Object>> cleaningRecords(@RequestParam LocalDate date) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.id AS assignmentId, cr.id AS recordId, d.work_date AS workDate,
                       h.name AS hotelName, r.floor_number AS floor, r.room_number AS roomNumber,
                       w.id AS workerId, w.employee_code AS employeeCode, w.name AS workerName,
                       t.name AS teamName, cr.time_slot AS timeSlot, cr.started_at AS startedAt,
                       cr.completed_at AS completedAt, cr.duration_minutes AS durationMinutes,
                       COALESCE(cr.difficulty, d.difficulty) AS difficulty, cr.notes
                FROM cleaning_assignments a
                JOIN daily_rooms d ON d.id = a.daily_room_id
                JOIN hotels h ON h.id = d.hotel_id
                JOIN hotel_rooms r ON r.id = d.room_id
                JOIN workers w ON w.id = a.worker_id
                JOIN cleaning_teams t ON t.id = w.team_id
                LEFT JOIN cleaning_records cr ON cr.assignment_id = a.id
                WHERE d.work_date = ? AND r.managed = TRUE AND h.active = TRUE
                ORDER BY h.name, r.floor_number, r.room_number
                """, date);
        List<Map<String, Object>> availableAmenities = jdbc.queryForList(
                "SELECT name FROM amenity_items WHERE active = TRUE ORDER BY id");
        Map<Long, Set<String>> checkedByRecord = new HashMap<>();
        jdbc.query("""
                SELECT cra.record_id, cra.amenity_name FROM cleaning_record_amenities cra
                JOIN cleaning_records cr ON cr.id = cra.record_id
                JOIN cleaning_assignments a ON a.id = cr.assignment_id
                JOIN daily_rooms d ON d.id = a.daily_room_id
                WHERE d.work_date = ? AND cra.checked = TRUE
                """, rs -> {
            checkedByRecord.computeIfAbsent(rs.getLong("record_id"), ignored -> new HashSet<>())
                    .add(rs.getString("amenity_name"));
        }, date);
        return rows.stream().map(row -> {
            Map<String, Object> result = new LinkedHashMap<>(row);
            Object recordId = row.get("RECORDID");
            Set<String> checked = recordId == null ? Set.of()
                    : checkedByRecord.getOrDefault(((Number) recordId).longValue(), Set.of());
            result.put("amenities", availableAmenities.stream()
                    .map(item -> Map.of("name", item.get("NAME"), "checked", checked.contains(item.get("NAME"))))
                    .toList());
            return result;
        }).toList();
    }

    @PutMapping("/schedules/{assignmentId}/record")
    @Transactional
    public Map<String, Object> saveCleaningRecord(@PathVariable long assignmentId,
                                                  @RequestBody CleaningRecordInput input) {
        Map<String, Object> assignment;
        try {
            assignment = jdbc.queryForMap("""
                    SELECT a.id, d.difficulty FROM cleaning_assignments a
                    JOIN daily_rooms d ON d.id = a.daily_room_id WHERE a.id = ?
                    """, assignmentId);
        } catch (EmptyResultDataAccessException exception) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "배정 정보를 찾을 수 없습니다.");
        }
        String timeSlot = required(input.timeSlot(), "청소 시간대");
        LocalTime startedAt = Objects.requireNonNull(input.startedAt(), "청소 시작 시간을 입력하세요.");
        LocalTime completedAt = Objects.requireNonNull(input.completedAt(), "완료 시간을 입력하세요.");
        long duration = Duration.between(startedAt, completedAt).toMinutes();
        if (duration <= 0) duration += 24 * 60L;
        if (duration > 12 * 60) throw new IllegalArgumentException("청소 소요 시간은 12시간 이내로 입력하세요.");
        int difficulty = input.difficulty() == null
                ? ((Number) assignment.get("DIFFICULTY")).intValue() : input.difficulty();
        if (difficulty < 1 || difficulty > 3) throw new IllegalArgumentException("난이도는 1~3이어야 합니다.");
        String notes = Optional.ofNullable(input.notes()).orElse("").trim();
        if (notes.length() > 2000) throw new IllegalArgumentException("특이사항은 2,000자 이내로 입력하세요.");
        Long recordId = jdbc.query("""
                SELECT id FROM cleaning_records WHERE assignment_id = ?
                """, rs -> rs.next() ? rs.getLong(1) : null, assignmentId);
        if (recordId == null) {
            recordId = insert("""
                    INSERT INTO cleaning_records(assignment_id, time_slot, started_at, completed_at,
                        duration_minutes, difficulty, notes)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, assignmentId, timeSlot, startedAt, completedAt, duration, difficulty, notes);
        } else {
            jdbc.update("""
                    UPDATE cleaning_records SET time_slot = ?, started_at = ?, completed_at = ?,
                        duration_minutes = ?, difficulty = ?, notes = ?, updated_at = CURRENT_TIMESTAMP
                    WHERE id = ?
                    """, timeSlot, startedAt, completedAt, duration, difficulty, notes, recordId);
        }

        Map<String, Boolean> requestedAmenities = Optional.ofNullable(input.amenities()).orElse(Map.of());
        List<String> activeAmenities = jdbc.queryForList(
                "SELECT name FROM amenity_items WHERE active = TRUE", String.class);
        Set<String> unknown = new HashSet<>(requestedAmenities.keySet());
        unknown.removeAll(activeAmenities);
        if (!unknown.isEmpty()) throw new IllegalArgumentException("등록되지 않았거나 비활성화된 비치 물품입니다: "
                + String.join(", ", unknown));
        jdbc.update("DELETE FROM cleaning_record_amenities WHERE record_id = ?", recordId);
        for (String amenity : activeAmenities) {
            jdbc.update("""
                    INSERT INTO cleaning_record_amenities(record_id, amenity_name, checked) VALUES (?, ?, ?)
                    """, recordId, amenity, Boolean.TRUE.equals(requestedAmenities.get(amenity)));
        }
        return Map.of("recordId", recordId, "assignmentId", assignmentId,
                "durationMinutes", duration, "difficulty", difficulty);
    }

    @GetMapping("/payroll/{year}/{month}")
    public Map<String, Object> payroll(@PathVariable int year, @PathVariable int month) {
        return payrollService.getMonthlyRecords(year, month);
    }

    @PostMapping("/payroll/{year}/{month}/generate")
    public Map<String, Object> generatePayroll(@PathVariable int year, @PathVariable int month) {
        return payrollService.generateMonthlyRecords(year, month);
    }

    @GetMapping("/payroll/{year}/{month}/export")
    public ResponseEntity<byte[]> exportPayroll(@PathVariable int year, @PathVariable int month) throws IOException {
        byte[] file = payrollService.exportMonthlyWorkbook(year, month);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"payroll-" + year + "-" + String.format("%02d", month) + ".xlsx\"")
                .body(file);
    }

    private Long findRoom(long hotelId, String roomNumber) {
        List<Long> ids = jdbc.query("SELECT id FROM hotel_rooms WHERE hotel_id = ? AND room_number = ?",
                (rs, rowNum) -> rs.getLong(1), hotelId, roomNumber);
        return ids.isEmpty() ? null : ids.getFirst();
    }

    private long insert(String sql, Object... values) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKeys().entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("id"))
                .map(Map.Entry::getValue)
                .filter(Number.class::isInstance)
                .map(Number.class::cast)
                .findFirst().orElse(null);
        if (key == null) throw new IllegalStateException("저장된 항목의 ID를 가져오지 못했습니다.");
        return key.longValue();
    }

    private void requireExists(String table, long id, String label) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE id = ?", Integer.class, id);
        if (count == null || count == 0) throw new IllegalArgumentException(label + "을(를) 찾을 수 없습니다.");
    }

    private Map<String, Object> workerById(long id) {
        Map<String, Object> worker = jdbc.queryForMap("""
                SELECT id, employee_code AS employeeCode, name, phone_number AS phoneNumber,
                       bank_name AS bankName, bank_account_number AS bankAccountNumber,
                       age, gender, home_address AS address, email, `role`, max_daily_rooms AS maxDailyRooms,
                       team_id AS teamId, active FROM workers WHERE id = ?
                """, id);
        worker.put("BANKACCOUNTNUMBER", encryption.decrypt((String) worker.get("BANKACCOUNTNUMBER")));
        return worker;
    }

    private static void validateWorker(WorkerInput input) {
        if (input == null) throw new IllegalArgumentException("직원 정보를 입력하세요.");
        required(input.employeeCode(), "직원 ID");
        required(input.name(), "직원 이름");
        required(input.phoneNumber(), "전화번호");
        required(input.bankName(), "거래 은행");
        required(input.bankAccountNumber(), "급여 통장 번호");
        if (input.bankAccountNumber().length() > 100) {
            throw new IllegalArgumentException("급여 통장번호는 100자 이내로 입력하세요.");
        }
        required(input.address(), "주소");
        String email = required(input.email(), "이메일 주소");
        if (!email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")) {
            throw new IllegalArgumentException("이메일 주소 형식을 확인하세요.");
        }
        if (input.age() == null || input.age() < 15 || input.age() > 100) {
            throw new IllegalArgumentException("나이는 15~100 사이여야 합니다.");
        }
        String gender = required(input.gender(), "성별").toUpperCase(Locale.ROOT);
        if (!Set.of("MALE", "FEMALE", "OTHER", "UNDISCLOSED").contains(gender)) {
            throw new IllegalArgumentException("성별 값이 올바르지 않습니다.");
        }
    }

    private Map<String, Object> updateStatus(String table, long id, Boolean active, String label) {
        if (active == null) throw new IllegalArgumentException("활성 상태를 입력하세요.");
        if (jdbc.update("UPDATE " + table + " SET active = ? WHERE id = ?", active, id) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, label + "을(를) 찾을 수 없습니다.");
        }
        return jdbc.queryForMap("SELECT * FROM " + table + " WHERE id = ?", id);
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "을(를) 입력하세요.");
        return value.trim();
    }

    private static String normalizeHeader(String value) {
        return value.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-]", "");
    }

    private static int column(Map<String, Integer> columns, String... names) {
        int found = optionalColumn(columns, names);
        if (found < 0) throw new IllegalArgumentException("엑셀 필수 열이 없습니다: " + names[0]);
        return found;
    }

    private static int optionalColumn(Map<String, Integer> columns, String... names) {
        for (String name : names) {
            Integer index = columns.get(normalizeHeader(name));
            if (index != null) return index;
        }
        return -1;
    }

    private static String cell(DataFormatter formatter, Row row, int column) {
        return formatter.formatCellValue(row.getCell(column)).trim();
    }

    private static int parseDifficulty(String value) {
        return switch (value.trim().toUpperCase(Locale.ROOT)) {
            case "1", "EASY", "쉬움", "하" -> 1;
            case "2", "MEDIUM", "보통", "중" -> 2;
            case "3", "HARD", "어려움", "상" -> 3;
            default -> throw new IllegalArgumentException("난이도는 1~3 또는 쉬움/보통/어려움이어야 합니다.");
        };
    }

    private static boolean parseBoolean(String value) {
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "", "false", "0", "no", "n", "아니오", "일반" -> false;
            case "true", "1", "yes", "y", "예", "우선" -> true;
            default -> throw new IllegalArgumentException("우선순위 값은 예/아니오로 입력하세요.");
        };
    }

    private static String safeMessage(Exception exception) {
        return exception.getMessage() == null ? "입력 값을 확인하세요." : exception.getMessage();
    }

    public record HotelInput(String name, String address) {}
    public record TeamInput(String name, long hotelId) {}
    public record WorkerInput(String employeeCode, String name, String phoneNumber, String bankName,
                              String bankAccountNumber, Integer age, String gender, String address,
                              String email, long teamId, String role, Integer maxDailyRooms) {}
    public record RoomInput(long hotelId, int floor, String roomNumber, Boolean managed) {}
    public record DayOffInput(LocalDate date) {}
    public record ActiveInput(Boolean active) {}
    public record ManagedInput(Boolean managed) {}
    public record AmenityInput(String name) {}
    public record AmenityDefaultsInput(List<AmenityDefaultInput> items) {}
    public record AmenityDefaultInput(Long id, Boolean active) {}
    public record CleaningRecordInput(String timeSlot, LocalTime startedAt, LocalTime completedAt,
                                      Integer difficulty, String notes, Map<String, Boolean> amenities) {}
}
