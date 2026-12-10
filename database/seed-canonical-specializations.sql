-- Standalone idempotent specialization catalog seed script for explicit DBA execution
-- (for example as hms_mig_prod after schema migrations complete).
-- Intentionally kept outside database/migration-manifest.json so the 10-migration DDL ledger
-- and ReleaseAttestationGate manifest contract remain unchanged.
-- Does NOT modify existing custom descriptions, doctors, doctor_applications, or placeholders.

BEGIN;
SET LOCAL search_path TO public, pg_catalog;
SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF strpos(lower(current_database()), 'hospital_management') > 0 THEN
        RAISE EXCEPTION 'Refusing to seed forbidden database name';
    END IF;
END $$;

INSERT INTO public.specializations (name, description)
SELECT v.name, v.description
FROM (VALUES
    ('Cardiology', 'Comprehensive cardiovascular care for heart health, hypertension, arrhythmias, and coronary conditions.'),
    ('Neurology', 'Advanced diagnosis and treatment of brain, spinal cord, and nervous system disorders.'),
    ('Orthopedics', 'Expert care for musculoskeletal system, joint replacements, fractures, and sports injuries.'),
    ('Dermatology', 'Clinical and cosmetic care for skin, hair, and nail conditions, allergies, and lesions.'),
    ('Pediatrics', 'Specialized, compassionate medical care for infants, children, and adolescents.'),
    ('Gynecology', 'Comprehensive women''s reproductive health, obstetrics, and preventive gynecological care.'),
    ('General Medicine', 'Primary healthcare, preventive medicine, chronic illness management, and diagnostic evaluations.'),
    ('Ophthalmology', 'Complete eye care, vision examinations, corrective treatments, and ocular surgery.'),
    ('ENT (Otolaryngology)', 'Specialized care for ear, nose, throat, sinuses, head, and neck conditions.'),
    ('Psychiatry', 'Mental health assessment, psychotherapy, behavioral medicine, and psychiatric care.'),
    ('Gastroenterology', 'Diagnosis and treatment of digestive tract, stomach, liver, pancreas, and intestinal diseases.'),
    ('Endocrinology', 'Specialized hormone, diabetes, thyroid, metabolism, and endocrine gland management.'),
    ('Urology', 'Comprehensive care for urinary tract, bladder, kidneys, and male reproductive health.'),
    ('Pulmonology', 'Expert respiratory care for lungs, asthma, COPD, chronic cough, and breathing disorders.'),
    ('Nephrology', 'Specialized kidney health, chronic kidney disease, dialysis, and electrolyte disorder management.'),
    ('Oncology', 'Comprehensive multidisciplinary cancer care, oncology consultations, and treatment therapies.')
) AS v(name, description)
WHERE NOT EXISTS (
    SELECT 1
    FROM public.specializations s
    WHERE lower(btrim(s.name)) = lower(v.name)
);

COMMIT;
