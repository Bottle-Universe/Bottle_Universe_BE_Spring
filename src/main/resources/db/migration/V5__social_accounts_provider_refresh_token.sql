-- Add provider_refresh_token on social_accounts for Apple Sign-In token revocation on account deletion.
-- All user-owned foreign keys in V1 (social_accounts, email_verifications, refresh_sessions,
-- product_reviews, user_products, scan_histories) and flavor_observations -> product_reviews
-- already define ON DELETE CASCADE.
ALTER TABLE social_accounts
    ADD COLUMN IF NOT EXISTS provider_refresh_token TEXT;
