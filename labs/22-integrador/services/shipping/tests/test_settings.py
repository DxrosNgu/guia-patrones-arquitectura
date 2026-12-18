from app.main import Settings, database_url


def test_the_password_in_the_url_is_used_when_none_comes_apart():
    settings = Settings(database_url="postgresql+psycopg://shipping:shipping@postgres:5432/shipping")
    assert database_url(settings).password == "shipping"


def test_a_password_that_comes_apart_replaces_the_one_in_the_url():
    settings = Settings(database_url="postgresql+psycopg://shipping@postgres:5432/shipping", database_password="s3cr'et@/:")
    url = database_url(settings)
    assert url.password == "s3cr'et@/:"
    assert (url.username, url.host, url.database) == ("shipping", "postgres", "shipping")
