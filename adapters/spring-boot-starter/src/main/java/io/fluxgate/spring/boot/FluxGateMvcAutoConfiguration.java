package io.fluxgate.spring.boot;

import io.fluxgate.api.FluxGate;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Map;

/** MVC is optional: no web stack is pulled into a non-web application. */
@AutoConfiguration(after = FluxGateAutoConfiguration.class)
@ConditionalOnClass(DispatcherServlet.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(FluxGate.class)
@ConditionalOnProperty(prefix = "fluxgate", name = "enabled", havingValue = "true")
public class FluxGateMvcAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(FluxGateRequestContextResolver.class)
    FluxGateRequestContextResolver fluxGateRequestContextResolver() {
        return (request, route) -> {
            String ip = request.getRemoteAddr();
            var principal = request.getUserPrincipal();
            String account = principal == null ? null : principal.getName();
            var attributes = account == null ? Map.<String, String>of()
                    : Map.of("account", account);
            return new FluxGate.RequestContext() {
                @Override
                public String ip() {
                    return ip;
                }

                @Override
                public String route() {
                    return route;
                }

                @Override
                public Map<String, String> attributes() {
                    return attributes;
                }
            };
        };
    }

    @Bean
    @ConditionalOnMissingBean(FluxGateMvcInterceptor.class)
    @ConditionalOnProperty(prefix = "fluxgate.mvc", name = "enabled", havingValue = "true", matchIfMissing = true)
    FluxGateMvcInterceptor fluxGateMvcInterceptor(FluxGate gate, FluxGateRequestContextResolver resolver) {
        return new FluxGateMvcInterceptor(gate, resolver);
    }

    @Bean
    @ConditionalOnProperty(prefix = "fluxgate.mvc", name = "enabled", havingValue = "true", matchIfMissing = true)
    WebMvcConfigurer fluxGateWebMvcConfigurer(FluxGateMvcInterceptor interceptor, FluxGateProperties properties) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor).order(properties.getMvc().getOrder());
            }
        };
    }
}
