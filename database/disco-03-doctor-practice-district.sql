-- Proposed migration for review. Existing applications retain their current status and a NULL district.
BEGIN;

ALTER TABLE public.doctor_applications
    ADD COLUMN practice_lgd_district_code integer,
    ADD CONSTRAINT ck_doctor_applications_practice_district_code CHECK (practice_lgd_district_code > 0);

COMMIT;
