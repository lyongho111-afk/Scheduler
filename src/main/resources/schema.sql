CREATE TABLE IF NOT EXISTS hotels (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(120) NOT NULL UNIQUE,
    address VARCHAR(255) NOT NULL DEFAULT '',
    active BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE IF NOT EXISTS cleaning_teams (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    hotel_id BIGINT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    UNIQUE (name, hotel_id),
    CONSTRAINT fk_cleaning_teams_hotel FOREIGN KEY (hotel_id) REFERENCES hotels(id)
);

CREATE TABLE IF NOT EXISTS workers (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    team_id BIGINT NOT NULL,
    employee_code VARCHAR(40) UNIQUE,
    name VARCHAR(120) NOT NULL,
    phone_number VARCHAR(30),
    bank_name VARCHAR(80),
    bank_account_number VARCHAR(512),
    age INT,
    gender VARCHAR(20),
    home_address VARCHAR(500),
    email VARCHAR(254),
    `role` VARCHAR(20) NOT NULL CHECK (`role` IN ('MANAGER', 'CLEANER')),
    max_daily_rooms INT NOT NULL DEFAULT 8 CHECK (max_daily_rooms > 0),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    CONSTRAINT fk_workers_team FOREIGN KEY (team_id) REFERENCES cleaning_teams(id)
);

CREATE TABLE IF NOT EXISTS hotel_rooms (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    hotel_id BIGINT NOT NULL,
    floor_number INT NOT NULL CHECK (floor_number > 0),
    room_number VARCHAR(20) NOT NULL,
    managed BOOLEAN NOT NULL DEFAULT TRUE,
    UNIQUE (hotel_id, room_number),
    CONSTRAINT fk_hotel_rooms_hotel FOREIGN KEY (hotel_id) REFERENCES hotels(id)
);

CREATE TABLE IF NOT EXISTS daily_rooms (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    work_date DATE NOT NULL,
    hotel_id BIGINT NOT NULL,
    room_id BIGINT NOT NULL,
    difficulty INT NOT NULL CHECK (difficulty BETWEEN 1 AND 3),
    priority BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE (work_date, room_id),
    KEY idx_daily_rooms_date (work_date),
    CONSTRAINT fk_daily_rooms_hotel FOREIGN KEY (hotel_id) REFERENCES hotels(id),
    CONSTRAINT fk_daily_rooms_room FOREIGN KEY (room_id) REFERENCES hotel_rooms(id)
);

CREATE TABLE IF NOT EXISTS days_off (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    worker_id BIGINT NOT NULL,
    off_date DATE NOT NULL,
    UNIQUE (worker_id, off_date),
    CONSTRAINT fk_days_off_worker FOREIGN KEY (worker_id) REFERENCES workers(id)
);

CREATE TABLE IF NOT EXISTS cleaning_assignments (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    daily_room_id BIGINT NOT NULL UNIQUE,
    worker_id BIGINT NOT NULL,
    estimated_minutes INT NOT NULL,
    confirmed BOOLEAN NOT NULL DEFAULT FALSE,
    KEY idx_assignments_worker (worker_id),
    CONSTRAINT fk_assignments_daily_room FOREIGN KEY (daily_room_id) REFERENCES daily_rooms(id),
    CONSTRAINT fk_assignments_worker FOREIGN KEY (worker_id) REFERENCES workers(id)
);

CREATE TABLE IF NOT EXISTS amenity_items (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(100) NOT NULL UNIQUE,
    active BOOLEAN NOT NULL DEFAULT TRUE
);

INSERT INTO amenity_items(name) SELECT '타월' WHERE NOT EXISTS (SELECT 1 FROM amenity_items WHERE name = '타월');
INSERT INTO amenity_items(name) SELECT '샴푸' WHERE NOT EXISTS (SELECT 1 FROM amenity_items WHERE name = '샴푸');
INSERT INTO amenity_items(name) SELECT '컨디셔너' WHERE NOT EXISTS (SELECT 1 FROM amenity_items WHERE name = '컨디셔너');
INSERT INTO amenity_items(name) SELECT '바디워시' WHERE NOT EXISTS (SELECT 1 FROM amenity_items WHERE name = '바디워시');
INSERT INTO amenity_items(name) SELECT '비누' WHERE NOT EXISTS (SELECT 1 FROM amenity_items WHERE name = '비누');
INSERT INTO amenity_items(name) SELECT '칫솔·치약' WHERE NOT EXISTS (SELECT 1 FROM amenity_items WHERE name = '칫솔·치약');
INSERT INTO amenity_items(name) SELECT '생수' WHERE NOT EXISTS (SELECT 1 FROM amenity_items WHERE name = '생수');
INSERT INTO amenity_items(name) SELECT '커피·티' WHERE NOT EXISTS (SELECT 1 FROM amenity_items WHERE name = '커피·티');

CREATE TABLE IF NOT EXISTS cleaning_records (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    assignment_id BIGINT NOT NULL UNIQUE,
    time_slot VARCHAR(30) NOT NULL,
    started_at TIME NOT NULL,
    completed_at TIME NOT NULL,
    duration_minutes INT NOT NULL CHECK (duration_minutes > 0),
    difficulty INT NOT NULL CHECK (difficulty BETWEEN 1 AND 3),
    notes VARCHAR(2000) NOT NULL DEFAULT '',
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_cleaning_records_assignment (assignment_id),
    CONSTRAINT fk_cleaning_records_assignment FOREIGN KEY (assignment_id) REFERENCES cleaning_assignments(id)
);

CREATE TABLE IF NOT EXISTS cleaning_record_amenities (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    record_id BIGINT NOT NULL,
    amenity_name VARCHAR(100) NOT NULL,
    checked BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE (record_id, amenity_name),
    CONSTRAINT fk_record_amenities_record FOREIGN KEY (record_id) REFERENCES cleaning_records(id)
);

CREATE TABLE IF NOT EXISTS payroll_periods (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    payroll_month DATE NOT NULL UNIQUE,
    generated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS payroll_monthly_records (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    period_id BIGINT NOT NULL,
    worker_id BIGINT NOT NULL,
    employee_code VARCHAR(40) NOT NULL,
    worker_name VARCHAR(120) NOT NULL,
    bank_name VARCHAR(80) NOT NULL,
    bank_account_number VARCHAR(512) NOT NULL,
    work_days INT NOT NULL,
    room_count INT NOT NULL,
    easy_room_count INT NOT NULL,
    medium_room_count INT NOT NULL,
    hard_room_count INT NOT NULL,
    total_minutes INT NOT NULL,
    UNIQUE (period_id, worker_id),
    CONSTRAINT fk_payroll_monthly_period FOREIGN KEY (period_id) REFERENCES payroll_periods(id),
    CONSTRAINT fk_payroll_monthly_worker FOREIGN KEY (worker_id) REFERENCES workers(id)
);

CREATE TABLE IF NOT EXISTS payroll_daily_records (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    period_id BIGINT NOT NULL,
    cleaning_record_id BIGINT NOT NULL,
    work_date DATE NOT NULL,
    employee_code VARCHAR(40) NOT NULL,
    worker_name VARCHAR(120) NOT NULL,
    hotel_name VARCHAR(120) NOT NULL,
    room_number VARCHAR(20) NOT NULL,
    time_slot VARCHAR(30) NOT NULL,
    started_at TIME NOT NULL,
    completed_at TIME NOT NULL,
    duration_minutes INT NOT NULL,
    difficulty INT NOT NULL,
    amenities VARCHAR(1000) NOT NULL,
    notes VARCHAR(2000) NOT NULL,
    KEY idx_payroll_daily_period (period_id),
    CONSTRAINT fk_payroll_daily_period FOREIGN KEY (period_id) REFERENCES payroll_periods(id)
);
