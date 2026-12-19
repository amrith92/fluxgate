package io.ratebraid.spring.boot;

import io.ratebraid.api.Ratebraid;
import io.ratebraid.core.policy.KeyDimension;
import io.ratebraid.core.policy.LimitPolicy;
import io.ratebraid.core.policy.PolicyMatcher;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RatebraidMvcTest {

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfig {
        @Bean
        OrdersController ordersController() {
            return new OrdersController();
        }
    }

    @RestController
    static class OrdersController {
        private final AtomicInteger invocations = new AtomicInteger();

        @GetMapping("/orders/{id}")
        public String order() {
            invocations.incrementAndGet();
            return "ok";
        }
    }

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RatebraidAutoConfiguration.class,
                    RatebraidMvcAutoConfiguration.class))
            .withUserConfiguration(WebConfig.class)
            .withPropertyValues("ratebraid.enabled=true", "ratebraid.policy-location=classpath:rate-limits.yaml",
                    "ratebraid.shard-capacity=64", "ratebraid.sketch-depth=2", "ratebraid.sketch-width=1024");

    @Test
    void mappedRouteSharesBudgetAndSpoofedAccountCannotBypassDenial() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(RatebraidMvcInterceptor.class);
            var mvc = MockMvcBuilders.webAppContextSetup(context.getSourceApplicationContext()).build();
            mvc.perform(get("/orders/123").principal(() -> "verified-a"))
                    .andExpect(status().isOk());
            mvc.perform(get("/orders/999").principal(() -> "verified-a")
                            .header("X-Account", "forged").header("X-Forwarded-For", "203.0.113.10"))
                    .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"))
                    .andExpect(header().string("Cache-Control", "no-store"));
            mvc.perform(get("/orders/456").principal(() -> "verified-b"))
                    .andExpect(status().isOk());
            mvc.perform(get("/orders/888").principal(() -> "verified-c"))
                    .andExpect(status().isTooManyRequests());
            assertThat(context.getBean(OrdersController.class).invocations).hasValue(2);
        });
    }

    @Test
    void mvcIntegrationCanBeDisabledWithoutDisablingGate() {
        runner.withPropertyValues("ratebraid.mvc.enabled=false").run(context -> {
            assertThat(context).hasSingleBean(Ratebraid.class);
            assertThat(context).doesNotHaveBean(RatebraidMvcInterceptor.class);
            var mvc = MockMvcBuilders.webAppContextSetup(context.getSourceApplicationContext()).build();
            mvc.perform(get("/orders/1")).andExpect(status().isOk());
            mvc.perform(get("/orders/2")).andExpect(status().isOk());
        });
    }

    @Test
    void defaultResolverIgnoresUntrustedHeadersAndUsesPrincipalAndTemplate() {
        var resolver = new RatebraidMvcAutoConfiguration().ratebraidRequestContextResolver();
        var request = new MockHttpServletRequest("GET", "/orders/123");
        request.setRemoteAddr("192.0.2.5");
        request.addHeader("X-Forwarded-For", "203.0.113.10");
        request.addHeader("X-Account", "forged");
        assertThat(resolver.resolve(request, "/orders/{id}").attributes()).isEmpty();
        request.setUserPrincipal(() -> "verified");
        var resolved = resolver.resolve(request, "/orders/{id}");
        assertThat(resolved.ip()).isEqualTo("192.0.2.5");
        assertThat(resolved.route()).isEqualTo("/orders/{id}");
        assertThat(resolved.attributes()).containsExactlyEntriesOf(java.util.Map.of("account", "verified"));
        assertThat(resolved.headers()).isEmpty();
    }

    @Test
    void asyncRedispatchOfSameHandlerDoesNotSpendAgain() throws Exception {
        var gate = Ratebraid.builder().withPolicies(List.of(new LimitPolicy("single", 0.001, 1, 60,
                PolicyMatcher.scoped(c -> true, List.of(KeyDimension.policy())))))
                .withShardCapacity(64).withSketch(2, 1024).build();
        var resolver = new RatebraidMvcAutoConfiguration().ratebraidRequestContextResolver();
        var interceptor = new RatebraidMvcInterceptor(gate, resolver);
        var controller = new OrdersController();
        var handler = new HandlerMethod(controller, OrdersController.class.getMethod("order"));
        var request = new MockHttpServletRequest("GET", "/orders/123");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/orders/{id}");
        assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), handler)).isTrue();
        request.setDispatcherType(DispatcherType.ASYNC);
        assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), handler)).isTrue();
        request.setDispatcherType(DispatcherType.REQUEST);
        var response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, handler)).isFalse();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(gate.limiter().stats().totalRequests()).isEqualTo(2);
    }

    @Test
    void disabledQuotaReturns429WithoutUnboundedRetryAfter() throws Exception {
        var gate = Ratebraid.builder().withPolicies(List.of(new LimitPolicy("disabled", 0, 0, 60))).build();
        var interceptor = new RatebraidMvcInterceptor(gate,
                new RatebraidMvcAutoConfiguration().ratebraidRequestContextResolver());
        var handler = new HandlerMethod(new OrdersController(), OrdersController.class.getMethod("order"));
        var request = new MockHttpServletRequest("GET", "/orders/1");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/orders/{id}");
        var response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, handler)).isFalse();
        assertThat(response.getHeader("Retry-After")).isNull();
        assertThat(response.getStatus()).isEqualTo(429);
    }
}
