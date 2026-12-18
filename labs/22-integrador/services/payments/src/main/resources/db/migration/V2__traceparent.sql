-- Lab 22: la traza viaja con el mensaje (ver Outbox.java).
ALTER TABLE outbox ADD COLUMN traceparent VARCHAR(60);

-- Lab 22: el id del cobro en la pasarela externa.
ALTER TABLE payments ADD COLUMN charge_id VARCHAR(40);
