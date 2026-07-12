-- V7 — миграция временных меток с VARCHAR(64) на timestamptz
-- Заменяет хрупкое хранение ISO-8601 строк на нативные временные метки с часовым поясом.
-- Пустые строки (DEFAULT '') заменяются на epoch перед кастом.

-- Обработка пустых строк перед кастом типа
UPDATE users SET created_at = '1970-01-01T00:00:00Z' WHERE created_at = '' OR created_at IS NULL;
UPDATE products SET created_at = '1970-01-01T00:00:00Z' WHERE created_at = '' OR created_at IS NULL;
UPDATE orders SET created_at = '1970-01-01T00:00:00Z' WHERE created_at = '' OR created_at IS NULL;
UPDATE reviews SET created_at = '1970-01-01T00:00:00Z' WHERE created_at = '' OR created_at IS NULL;
UPDATE device_pins SET created_at = '1970-01-01T00:00:00Z' WHERE created_at = '' OR created_at IS NULL;
UPDATE device_pins SET last_used_at = '1970-01-01T00:00:00Z' WHERE last_used_at = '' OR last_used_at IS NULL;

-- Конвертация колонок с VARCHAR на timestamptz
ALTER TABLE users ALTER COLUMN created_at DROP DEFAULT;
ALTER TABLE users ALTER COLUMN created_at TYPE timestamptz USING created_at::timestamptz;
ALTER TABLE users ALTER COLUMN created_at SET DEFAULT now();

ALTER TABLE products ALTER COLUMN created_at DROP DEFAULT;
ALTER TABLE products ALTER COLUMN created_at TYPE timestamptz USING created_at::timestamptz;
ALTER TABLE products ALTER COLUMN created_at SET DEFAULT now();

ALTER TABLE orders ALTER COLUMN created_at DROP DEFAULT;
ALTER TABLE orders ALTER COLUMN created_at TYPE timestamptz USING created_at::timestamptz;
ALTER TABLE orders ALTER COLUMN created_at SET DEFAULT now();

ALTER TABLE reviews ALTER COLUMN created_at DROP DEFAULT;
ALTER TABLE reviews ALTER COLUMN created_at TYPE timestamptz USING created_at::timestamptz;
ALTER TABLE reviews ALTER COLUMN created_at SET DEFAULT now();

ALTER TABLE device_pins ALTER COLUMN created_at DROP DEFAULT;
ALTER TABLE device_pins ALTER COLUMN created_at TYPE timestamptz USING created_at::timestamptz;
ALTER TABLE device_pins ALTER COLUMN created_at SET DEFAULT now();

ALTER TABLE device_pins ALTER COLUMN last_used_at DROP DEFAULT;
ALTER TABLE device_pins ALTER COLUMN last_used_at TYPE timestamptz USING last_used_at::timestamptz;
ALTER TABLE device_pins ALTER COLUMN last_used_at SET DEFAULT now();

ALTER TABLE device_pins ALTER COLUMN locked_until DROP DEFAULT;
ALTER TABLE device_pins ALTER COLUMN locked_until TYPE timestamptz USING locked_until::timestamptz;
