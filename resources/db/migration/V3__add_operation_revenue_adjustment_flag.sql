ALTER TABLE operations
    ADD COLUMN affects_revenue BOOLEAN DEFAULT NULL;

COMMENT ON COLUMN operations.affects_revenue IS
    'Whether the operation involves a revenue adjustment; maintained manually.';
