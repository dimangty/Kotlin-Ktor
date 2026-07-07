-- V2__seed_data.sql — начальные данные каталога

-- Категории
INSERT INTO categories (id, name, parent_id, icon_url, sort_order) VALUES
    ('11111111-1111-1111-1111-111111111111', 'Электроника', NULL, '/icons/electronics.svg', 10),
    ('22222222-2222-2222-2222-222222222222', 'Дом', NULL, '/icons/home.svg', 20),
    ('33333333-3333-3333-3333-333333333333', 'Спорт', NULL, '/icons/sport.svg', 30),
    ('44444444-4444-4444-4444-444444444444', 'Дети', NULL, '/icons/kids.svg', 40),
    ('55555555-5555-5555-5555-555555555555', 'Наушники', '11111111-1111-1111-1111-111111111111', '/icons/headphones.svg', 10);

-- Товары
INSERT INTO products (id, category_id, name, description, price, discount_price, stock, rating, is_active, sold_last_30_days) VALUES
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1', '55555555-5555-5555-5555-555555555555', 'Беспроводные наушники', 'Шумоподавление, Bluetooth 5.3, USB-C и до 32 часов работы.', 4990.00, NULL, 18, 4.7, TRUE, 340),
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa2', '22222222-2222-2222-2222-222222222222', 'Кухонный блендер', 'Стеклянная чаша, 6 скоростей и режим колки льда.', 6490.00, NULL, 9, 4.6, TRUE, 280),
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa3', '33333333-3333-3333-3333-333333333333', 'Фитнес-браслет', 'Пульс, сон, тренировки и защита от воды.', 3990.00, 3490.00, 24, 4.5, TRUE, 180),
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa4', '44444444-4444-4444-4444-444444444444', 'Детский рюкзак', 'Легкий рюкзак с эргономичной спинкой.', 2490.00, NULL, 31, 4.8, TRUE, 155),
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa5', '22222222-2222-2222-2222-222222222222', 'Настольная лампа', 'Теплый и холодный свет, диммер и компактное основание.', 1990.00, NULL, 45, 4.4, TRUE, 121);

-- Изображения товаров (одно фото на каждый товар)
INSERT INTO product_images (product_id, url, sort_order) VALUES
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa1', 'headphones.jpg', 0),
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa2', 'blender.jpg', 0),
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa3', 'watch.jpg', 0),
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa4', 'backpack.jpg', 0),
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaa5', 'lamp.jpg', 0);
