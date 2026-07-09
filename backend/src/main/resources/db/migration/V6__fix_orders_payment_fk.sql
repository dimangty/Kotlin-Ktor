-- V6 — делаем fk_orders_payment DEFERRABLE для защиты от будущих ошибок порядка вставки
-- (H1 fix: order теперь вставляется с payment_id = NULL, затем платёж, затем UPDATE)

ALTER TABLE orders DROP CONSTRAINT IF EXISTS fk_orders_payment RESTRICT;
ALTER TABLE orders ADD CONSTRAINT fk_orders_payment
    FOREIGN KEY (payment_id) REFERENCES payments(id)
    ON DELETE SET NULL DEFERRABLE INITIALLY DEFERRED;
