ALTER TABLE balances
    ADD COLUMN contact TEXT;

ALTER TABLE operations
    DROP CONSTRAINT operations_type_check;

ALTER TABLE operations
    ADD CONSTRAINT operations_type_check CHECK (
        type IN (
            'LOGIN',
            'LOGOUT',
            'ADMIN_ADD',
            'ADMIN_REMOVE',
            'ADMIN_ADJUST',
            'BALANCE_QUERY',
            'CHANGES_QUERY',
            'BILL_QUERY',
            'GUEST_PROFILE_UPDATE',
            'RATE_UPDATE',
            'DEBTS_QUERY'
        )
    );
