-- Hibernate-created schemas already protect this key. Flyway-created schemas also need it.
CREATE UNIQUE INDEX IF NOT EXISTS uq_return_orders_factory_number
    ON return_orders (factory_id, return_number);
