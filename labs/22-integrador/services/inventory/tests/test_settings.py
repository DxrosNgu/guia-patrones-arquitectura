from app.main import Settings, database_url


def test_the_password_in_the_url_is_used_when_none_comes_apart():
    settings = Settings(database_url="postgresql+psycopg://inventory:inventory@postgres:5432/inventory")
    assert database_url(settings).password == "inventory"


def test_a_password_that_comes_apart_replaces_the_one_in_the_url():
    settings = Settings(database_url="postgresql+psycopg://inventory@postgres:5432/inventory", database_password="s3cr'et@/:")
    url = database_url(settings)
    assert url.password == "s3cr'et@/:"
    assert (url.username, url.host, url.database) == ("inventory", "postgres", "inventory")
