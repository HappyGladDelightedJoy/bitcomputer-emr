# Redis AUTH and TLS

Spring Boot creates the Lettuce connection factory using standard `spring.data.redis.*`
properties. Existing host/port connections without a password or TLS continue to work.
The application's string key and JSON value serializers are unchanged.

For authenticated Memorystore with a mounted CA certificate, configure:

```text
SPRING_DATA_REDIS_PASSWORD=<supplied through a Kubernetes Secret>
SPRING_DATA_REDIS_SSL_ENABLED=true
SPRING_DATA_REDIS_SSL_BUNDLE=redis
SPRING_SSL_BUNDLE_PEM_REDIS_TRUSTSTORE_CERTIFICATE=file:/var/run/emr-secrets/redis-ca.pem
EMR_REDIS_SSL_VERIFY_MODE=CA
```

`EMR_REDIS_SSL_VERIFY_MODE` defaults to `FULL`: certificate chain and hostname
verification. `CA` retains certificate chain validation using the configured trust
bundle and omits hostname matching, for Memorystore certificates whose hostname
cannot match the private endpoint. Only `FULL` and `CA` are accepted. CA mode fails
startup unless TLS and a non-empty bundle trust store are configured. There is no
trust-all mode. Rotate the mounted CA bundle with the service's certificate lifecycle.

The targeted `RedisCompatibilityTest` uses an isolated Spring context, no database
or Redis server, and local TLS sockets to verify trusted-certificate acceptance and
unrelated-CA rejection using Lettuce's effective SSL options. Files in
`src/test/resources/redis` are disposable test-only certificates and a server PKCS12
key store (password `test-only-password`); never use them for deployment. These tests
do not constitute a live Memorystore connection test.

The existing integration-test profile excludes Redis auto-configuration;
`TestRedisConfig` therefore supplies a mock connection factory as well as templates.

Deployment caveat: `DataInitializer` performs startup DML even with
`spring.jpa.hibernate.ddl-auto=validate`. Confirm Cloud SQL primary state and explicit
write authority before starting the application. This Redis change does not modify
that initializer. Cloud SQL Auth Proxy provides the database transport; this change
does not add JDBC SSL properties.
