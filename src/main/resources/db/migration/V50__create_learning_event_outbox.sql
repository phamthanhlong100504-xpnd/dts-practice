CREATE TABLE learning_event_outbox (
    event_sequence bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id uuid NOT NULL UNIQUE,
    result_key varchar(255) NOT NULL UNIQUE CHECK (btrim(result_key) <> ''),
    user_id uuid NOT NULL,
    source_session_id uuid NOT NULL,
    source_type varchar(40) NOT NULL,
    event_type varchar(64) NOT NULL,
    schema_version integer NOT NULL CHECK (schema_version >= 1),
    occurred_at timestamptz NOT NULL,
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    last_error varchar(64),
    learning_claim_token uuid,
    learning_lease_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_learning_event_outbox_lease
        CHECK ((learning_claim_token IS NULL) = (learning_lease_until IS NULL))
);

CREATE INDEX ix_learning_event_outbox_pending
    ON learning_event_outbox(next_attempt_at,event_sequence) WHERE published_at IS NULL;
