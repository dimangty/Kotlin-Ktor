-- V4__order_number_sequence.sql — sequence для thread-safe генерации номеров заказов
CREATE SEQUENCE IF NOT EXISTS order_number_seq START WITH 1042 INCREMENT BY 1;
