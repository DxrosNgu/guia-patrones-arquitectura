#!/bin/sh
# Se ejecuta UNA sola vez: cuando el volumen de datos está vacío.
# Para volver a ejecutarlo: docker compose down -v
#
# Una base y un usuario por servicio. La contraseña de cada usuario sale, en este orden, de:
#   1. el archivo /run/secrets/<base>_db_password   (ambiente prod: Compose monta el secreto)
#   2. la variable <BASE>_DB_PASSWORD                (ambiente dev: la inyecta el pipeline)
#   3. el nombre de la base                          (local: nada que proteger, funciona sin pasos previos)
set -eu

password_for() {
  file="/run/secrets/$1_db_password"
  var="$(echo "$1" | tr '[:lower:]' '[:upper:]')_DB_PASSWORD"
  if [ -r "$file" ]; then
    cat "$file"
  else
    eval "printf '%s' \"\${$var:-$1}\""
  fi
}

for db in $APP_DATABASES; do
  echo "Creando base y usuario: $db"
  # :'password' hace que psql cite el valor: una comilla dentro de la contraseña no rompe el SQL.
  psql -v ON_ERROR_STOP=1 -v password="$(password_for "$db")" --username "$POSTGRES_USER" --dbname postgres <<EOSQL
CREATE USER $db WITH PASSWORD :'password';
CREATE DATABASE $db OWNER $db;
-- Solo su dueño puede conectarse: así se ve "Database per Service".
REVOKE CONNECT ON DATABASE $db FROM PUBLIC;
EOSQL
done
