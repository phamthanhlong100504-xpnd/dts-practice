ALTER TABLE simulation_exam_sessions DROP CONSTRAINT simulation_exam_preset_scope_check;

ALTER TABLE simulation_exam_sessions ADD CONSTRAINT simulation_exam_preset_scope_check CHECK (
    (mode = 'RANDOM' AND preset_set_id IS NULL AND preset_version_id IS NULL AND preset_snapshot IS NULL)
    OR (mode = 'PRESET'
        AND preset_set_id IS NOT NULL AND preset_version_id IS NOT NULL AND preset_snapshot IS NOT NULL
        AND jsonb_typeof(preset_snapshot) = 'object' AND passing_score = 35
        AND preset_snapshot->>'presetSetId' IS NOT NULL AND preset_snapshot->>'presetSetId' = preset_set_id::text
        AND preset_snapshot->>'presetVersionId' IS NOT NULL AND preset_snapshot->>'presetVersionId' = preset_version_id::text
        AND preset_snapshot->>'title' IS NOT NULL AND length(preset_snapshot->>'title') BETWEEN 1 AND 200
        AND length(btrim(preset_snapshot->>'title')) > 0
        AND preset_snapshot->>'manifestSha256' IS NOT NULL AND preset_snapshot->>'manifestSha256' ~ '^[a-f0-9]{64}$'
        AND preset_snapshot->>'sourceSha256' IS NOT NULL AND preset_snapshot->>'sourceSha256' ~ '^[a-f0-9]{64}$'
        AND preset_snapshot->>'sourceVersion' IS NOT NULL
        AND preset_snapshot->>'sourceVersion' ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$'
        AND preset_snapshot->>'code' IS NOT NULL AND preset_snapshot->>'displayOrder' IS NOT NULL
        AND CASE
            WHEN preset_snapshot->>'sourceVersion' = 'admin-simulation-presets-v1' THEN
                CASE WHEN preset_snapshot->>'displayOrder' ~ '^[1-9][0-9]{0,9}$' THEN
                    (preset_snapshot->>'displayOrder')::bigint <= 2147483647
                    AND preset_snapshot->>'code' = 'SIM-SET-' || lpad(
                        preset_snapshot->>'displayOrder', greatest(2, length(preset_snapshot->>'displayOrder')), '0')
                ELSE false END
            ELSE preset_snapshot->>'code' ~ '^SIM-SET-(0[1-9]|1[0-5])$'
                AND (preset_snapshot->>'displayOrder')::integer BETWEEN 1 AND 15
        END)
);
