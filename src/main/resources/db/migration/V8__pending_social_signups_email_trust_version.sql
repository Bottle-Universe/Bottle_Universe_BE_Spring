-- Track email-trust policy version on pending_social_signups so rows created by older app
-- instances during rolling deployments (NULL or older version) are not trusted for Google/Kakao.
ALTER TABLE pending_social_signups
    ADD COLUMN email_trust_version SMALLINT;
