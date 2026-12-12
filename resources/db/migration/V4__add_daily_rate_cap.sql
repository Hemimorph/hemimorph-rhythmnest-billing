CREATE TABLE rate_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    daily_max_amount BIGINT NOT NULL CHECK (daily_max_amount >= -1)
);
