-- Schema ban đầu: 4 bảng, CHỈ có khoá chính và khoá ngoại.
-- Cố ý chưa có index phụ, chưa có index cho cột khoá ngoại: P04 tái hiện truy vấn chậm rồi thêm index (V002–V006).
-- Cột customers.full_name được đổi thành name ở P19 (V013–V016).

CREATE TABLE customers (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    email      text        NOT NULL,
    full_name  text        NOT NULL,
    phone      text,
    city       text        NOT NULL,
    country    text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE products (
    id       bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    sku      text          NOT NULL,
    name     text          NOT NULL,
    category text          NOT NULL,
    price    numeric(12,2) NOT NULL,
    stock    integer       NOT NULL DEFAULT 0
);

CREATE TABLE orders (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_id  bigint        NOT NULL REFERENCES customers (id),
    status       text          NOT NULL,      -- PENDING | PAID | SHIPPED | DONE | CANCELLED
    total_amount numeric(14,2) NOT NULL,
    note         text,
    created_at   timestamptz   NOT NULL DEFAULT now(),
    updated_at   timestamptz   NOT NULL DEFAULT now()
);

CREATE TABLE order_items (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id   bigint        NOT NULL REFERENCES orders (id),
    product_id bigint        NOT NULL REFERENCES products (id),
    quantity   integer       NOT NULL,
    unit_price numeric(12,2) NOT NULL
);
