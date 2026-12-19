package io.ratebraid.examples;

import io.ratebraid.api.Ratebraid;
import io.ratebraid.api.RateLimitResult;
import spark.Service;
import spark.Spark;

public final class DemoServer {

    public static void main(String[] args) {
        Ratebraid limiter = Ratebraid.builder()
                // See docs/TUNING_GUIDE.md for sizing guidance on cache and sketch options.
                .withSecret("demo-secret")
                .withShardCapacity(32_768)
                .withSketch(4, 1 << 15)
                .build();
        Service http = Service.ignite().ipAddress("127.0.0.1").port(8080);
        http.before((request, response) -> {
            RateLimitResult result = limiter.check(new Ratebraid.RequestContext() {
                @Override
                public String ip() {
                    return request.ip();
                }

                @Override
                public String route() {
                    return request.pathInfo();
                }
            });
            if (!result.isAllowed()) {
                response.status(429);
                response.header("Retry-After", String.valueOf(result.retryAfter().seconds()));
                Spark.halt(429, "Too many requests\n");
            }
        });
        http.get("/*", (request, response) -> "OK\n");
    }

}
