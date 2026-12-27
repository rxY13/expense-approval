ALTER TABLE expense_action ADD CONSTRAINT valid_transition CHECK (
        (version = 0 AND operation = 'CREATE' AND from_status IS NULL AND to_status = 'DRAFT')
        OR (version > 0 AND from_status IS NOT NULL AND (
            (operation = 'SUBMIT' AND from_status = 'DRAFT' AND to_status = 'SUBMITTED')
            OR (operation = 'WITHDRAW' AND from_status = 'SUBMITTED' AND to_status = 'DRAFT')
            OR (operation = 'REVISE' AND from_status IN ('DRAFT', 'REJECTED') AND to_status = 'DRAFT')
            OR (operation = 'APPROVE' AND from_status = 'SUBMITTED' AND to_status = 'APPROVED')
            OR (operation = 'REJECT' AND from_status = 'SUBMITTED' AND to_status = 'REJECTED'
                AND comment_text IS NOT NULL AND CHAR_LENGTH(TRIM(comment_text)) > 0)
        ))
    );
