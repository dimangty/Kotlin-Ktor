-- V3__add_product_created_at.sql — добавляет колонку created_at в таблицу products для сортировки по новизне
ALTER TABLE products ADD COLUMN IF NOT EXISTS created_at VARCHAR(64) NOT NULL DEFAULT '';
-- Заполняем существующие товары текущей меткой времени для корректной сортировки
UPDATE products SET created_at = CURRENT_TIMESTAMP WHERE created_at = '' OR created_at IS NULL;
