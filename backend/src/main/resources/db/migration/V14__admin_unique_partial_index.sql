-- V14: Unique partial index to ensure at most one admin exists
-- Prevents bootstrap admin race condition where two concurrent registrations
-- of admin emails could both read "no admin exists" and both become admin.
CREATE UNIQUE INDEX IF NOT EXISTS users_admin_unique_idx
    ON users (is_admin) WHERE is_admin = TRUE;
