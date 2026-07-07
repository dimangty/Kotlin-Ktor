-- V4__order_number_unique.sql — уникальный индекс на orders.number для предотвращения дубликатов
ALTER TABLE orders ADD CONSTRAINT IF NOT EXISTS orders_number_unique UNIQUE (number);
