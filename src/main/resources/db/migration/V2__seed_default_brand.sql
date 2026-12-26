WITH inserted_profile AS (
INSERT INTO brand_profiles (id, tenant_id, slug, name, active_version)
VALUES (
    '11111111-1111-1111-1111-111111111111',
    'default',
    'engineering-blog',
    'Engineering Blog',
    1
    )
ON CONFLICT (tenant_id, slug) DO UPDATE SET name = EXCLUDED.name
                                     RETURNING id
                                     )
                                 INSERT INTO brand_profile_versions (
    brand_profile_id, version, tone, audience, forbidden_words, formatting_rules
)
SELECT
    id,
    1,
    'Clear, pragmatic, engineering-first',
    'Backend & platform engineers',
    '["synergy","game-changer","revolutionary"]'::jsonb,
    '{"maxSocialChars":1200,"includeCitations":true}'::jsonb
FROM inserted_profile
    ON CONFLICT (brand_profile_id, version) DO NOTHING;