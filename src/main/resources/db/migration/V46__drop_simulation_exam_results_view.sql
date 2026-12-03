-- Drop legacy compatibility view and trigger left over from V39 now that
-- SimulationExamRepository reads/writes simulation_exam_sessions directly.
DROP VIEW IF EXISTS simulation_exam_results CASCADE;
DROP FUNCTION IF EXISTS trg_simulation_exam_results_io() CASCADE;

-- Clean up V35 helper routine referencing simulation_exam_results%ROWTYPE (detached in V43).
DROP FUNCTION IF EXISTS dts_simulation_emit_exam(UUID, BOOLEAN);

-- Restore terminal-state immutability guard on simulation_exam_sessions (covering embedded result columns).
CREATE OR REPLACE FUNCTION simulation_exam_guard_session()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Simulation exam audit is retained';
    END IF;
    IF OLD.status IN ('COMPLETED', 'CANCELLED') AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'Terminal simulation exam is immutable';
    END IF;
    IF ROW(NEW.id, NEW.user_id, NEW.mode, NEW.license_class, NEW.bank_version, NEW.scoring_version,
           NEW.manifest_sha256, NEW.create_key, NEW.create_sha256, NEW.created_at, NEW.started_at)
       IS DISTINCT FROM
       ROW(OLD.id, OLD.user_id, OLD.mode, OLD.license_class, OLD.bank_version, OLD.scoring_version,
           OLD.manifest_sha256, OLD.create_key, OLD.create_sha256, OLD.created_at, OLD.started_at)
    THEN
        RAISE EXCEPTION 'Simulation exam snapshot is immutable';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
