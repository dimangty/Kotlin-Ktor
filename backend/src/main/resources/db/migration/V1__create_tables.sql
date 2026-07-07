-- V1__create_tables.sql — схема БД ShopKMP по ERD из README
-- Все таблицы используют UUID как первичный ключ.

CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

-- Пользователи (учётная запись покупателя)
CREATE TABLE users (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    email VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(512) NOT NULL DEFAULT '',
    full_name VARCHAR(255) NOT NULL,
    phone VARCHAR(32) NOT NULL DEFAULT '',
    avatar_url TEXT,
    default_address_id UUID,
    is_admin BOOLEAN NOT NULL DEFAULT FALSE,
    created_at VARCHAR(64) NOT NULL DEFAULT ''
);

-- Категории каталога
CREATE TABLE categories (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    name VARCHAR(255) NOT NULL,
    parent_id UUID REFERENCES categories(id) ON DELETE SET NULL,
    icon_url TEXT NOT NULL DEFAULT '',
    sort_order INT NOT NULL DEFAULT 0
);

-- Товары
CREATE TABLE products (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    category_id UUID NOT NULL REFERENCES categories(id) ON DELETE RESTRICT,
    name VARCHAR(255) NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    price DECIMAL(12, 2) NOT NULL,
    discount_price DECIMAL(12, 2),
    stock INT NOT NULL DEFAULT 0,
    rating DOUBLE PRECISION NOT NULL DEFAULT 0,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    sold_last_30_days INT NOT NULL DEFAULT 0
);

-- Изображения товаров (один товар — много фото)
CREATE TABLE product_images (
    id SERIAL PRIMARY KEY,
    product_id UUID NOT NULL REFERENCES products(id) ON DELETE CASCADE,
    url TEXT NOT NULL,
    sort_order INT NOT NULL DEFAULT 0
);

-- Корзина (одна активная корзина на пользователя, хранит позиции)
CREATE TABLE cart_items (
    id SERIAL PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    product_id UUID NOT NULL REFERENCES products(id) ON DELETE CASCADE,
    quantity INT NOT NULL DEFAULT 0,
    UNIQUE(user_id, product_id)
);

-- Адреса доставки
CREATE TABLE addresses (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    city VARCHAR(255) NOT NULL,
    street VARCHAR(255) NOT NULL,
    house VARCHAR(64) NOT NULL,
    apartment VARCHAR(64) NOT NULL DEFAULT '',
    comment TEXT
);

-- Заказы
CREATE TABLE orders (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    number INT NOT NULL UNIQUE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    status VARCHAR(32) NOT NULL DEFAULT 'CREATED',
    total_amount DECIMAL(12, 2) NOT NULL,
    delivery_address_id UUID NOT NULL REFERENCES addresses(id) ON DELETE RESTRICT,
    payment_id UUID,
    created_at VARCHAR(64) NOT NULL DEFAULT '',
    comment TEXT
);

-- Позиции заказов (снимок цен на момент заказа)
CREATE TABLE order_items (
    id SERIAL PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    product_id UUID NOT NULL,
    product_name VARCHAR(255) NOT NULL,
    quantity INT NOT NULL,
    price_snapshot DECIMAL(12, 2) NOT NULL
);

-- Платежи
CREATE TABLE payments (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    method VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    amount DECIMAL(12, 2) NOT NULL,
    transaction_id VARCHAR(255)
);

-- Отзывы на товары
CREATE TABLE reviews (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    product_id UUID NOT NULL REFERENCES products(id) ON DELETE CASCADE,
    rating INT NOT NULL CHECK (rating >= 1 AND rating <= 5),
    text TEXT NOT NULL,
    created_at VARCHAR(64) NOT NULL DEFAULT '',
    UNIQUE(user_id, product_id)
);

-- PIN-коды устройств (серверная проверка)
CREATE TABLE device_pins (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    device_id UUID NOT NULL,
    device_name VARCHAR(255) NOT NULL DEFAULT '',
    pin_hash TEXT NOT NULL,
    failed_attempts INT NOT NULL DEFAULT 0,
    lock_count INT NOT NULL DEFAULT 0,
    locked_until VARCHAR(64),
    created_at VARCHAR(64) NOT NULL DEFAULT '',
    last_used_at VARCHAR(64) NOT NULL DEFAULT '',
    UNIQUE(user_id, device_id)
);

-- Индексы для часто используемых запросов
CREATE INDEX idx_products_category ON products(category_id);
CREATE INDEX idx_products_active ON products(is_active);
CREATE INDEX idx_cart_items_user ON cart_items(user_id);
CREATE INDEX idx_orders_user ON orders(user_id);
CREATE INDEX idx_orders_status ON orders(status);
CREATE INDEX idx_payments_order ON payments(order_id);
CREATE INDEX idx_reviews_product ON reviews(product_id);
CREATE INDEX idx_device_pins_device ON device_pins(device_id);
CREATE INDEX idx_order_items_order ON order_items(order_id);

-- Внешний ключ: default_address_id ссылается на addresses
ALTER TABLE users ADD CONSTRAINT fk_users_default_address
    FOREIGN KEY (default_address_id) REFERENCES addresses(id) ON DELETE SET NULL;

-- Внешний ключ: orders.payment_id ссылается на payments
ALTER TABLE orders ADD CONSTRAINT fk_orders_payment
    FOREIGN KEY (payment_id) REFERENCES payments(id) ON DELETE SET NULL;
