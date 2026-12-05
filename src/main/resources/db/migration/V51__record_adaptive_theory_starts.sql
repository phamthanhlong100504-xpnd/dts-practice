ALTER TABLE public.exams
    ADD COLUMN adaptive_request_hash char(64),
    ADD COLUMN adaptive_learning_timezone varchar(64),
    ADD CONSTRAINT ck_exams_adaptive_start_context CHECK (
        (mode IS NOT DISTINCT FROM 'ADAPTIVE') = (adaptive_request_hash IS NOT NULL)
        AND ((adaptive_request_hash IS NULL) = (adaptive_learning_timezone IS NULL))
        AND (adaptive_request_hash IS NULL OR adaptive_request_hash ~ '^[a-f0-9]{64}$')
    );
