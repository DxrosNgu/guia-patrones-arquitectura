# Secretos del ambiente prod del lab 22

Cada `*.txt` es un secreto que Compose monta en `/run/secrets/<nombre>` (ver `compose.prod.yaml`).
Los `*.txt` **no se versionan**: solo los `*.example`.

```bash
for f in secrets/*.example; do cp "$f" "${f%.example}"; done   # y cambia cada valor
```

| Archivo | Quién lo lee |
|---|---|
| `postgres_admin_password.txt` | Postgres (`POSTGRES_PASSWORD_FILE`) |
| `orders_db_password.txt`, `inventory_db_password.txt`, `payments_db_password.txt`, `shipping_db_password.txt` | El init de Postgres (crea cada usuario con su contraseña) **y** el servicio dueño de esa base (`*_FILE`) |
| `keycloak_admin_password.txt` | Keycloak (envolviendo su arranque: la imagen no entiende `*_FILE`) |
| `grafana_admin_password.txt` | Grafana (`$__file{...}` en `GF_SECURITY_ADMIN_PASSWORD`) |

⚠️ Postgres solo lee las contraseñas al **crear** el volumen. Si las cambias después, hace falta
`docker compose ... down -v` (borra los datos) o un `ALTER USER`.
