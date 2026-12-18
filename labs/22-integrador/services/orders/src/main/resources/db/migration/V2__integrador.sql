-- Lab 22 · lo que el integrador le agrega a pedidos (sobre la saga del lab 17).

-- El CATÁLOGO es dato de referencia: una tabla dentro de pedidos, no un servicio aparte.
-- El precio sale de AQUÍ, nunca del navegador (ver lab 05, L05-2).
CREATE TABLE products (
    sku   VARCHAR(20)   PRIMARY KEY,
    name  VARCHAR(100)  NOT NULL,
    price NUMERIC(12,2) NOT NULL
);
INSERT INTO products VALUES
  ('INV-001', 'Paraguas solar', 49.90),
  ('INV-002', 'Lámpara de agua salada', 89.00),
  ('INV-003', 'Mochila con ventilador', 120.00),
  ('INV-004', 'Taza que avisa cuando se enfría', 25.50),
  ('INV-005', 'Zapatillas autolimpiantes', 159.00),
  ('INV-006', 'Maceta que pide agua', 39.90);

-- El nombre viaja en el pedido: el historial (CQRS) lo muestra sin preguntarle a nadie.
ALTER TABLE order_items ADD COLUMN name VARCHAR(100);

-- Cada evento de dominio sube la versión: el historial la usa para "leer lo que escribí" (lab 14).
ALTER TABLE orders ADD COLUMN version INT NOT NULL DEFAULT 1;

-- La traza viaja con el mensaje: el relay la pone como header de Kafka (ver Outbox.java).
ALTER TABLE outbox ADD COLUMN traceparent VARCHAR(60);
