package io.ratebraid.spring.boot;

import io.ratebraid.api.Ratebraid;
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
@AutoConfiguration(after = RatebraidAutoConfiguration.class)
@ConditionalOnClass(DispatcherServlet.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(Ratebraid.class)
@ConditionalOnProperty(prefix = "ratebraid", name = "enabled", havingValue = "true")
public class RatebraidMvcAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(RatebraidRequestContextResolver.class)
    RatebraidRequestContextResolver ratebraidRequestContextResolver() {
        return (request, route) -> {
            String ip = request.getRemoteAddr();
            var principal = request.getUserPrincipal();
            String account = principal == null ? null : principal.getName();
            var attributes = account == null ? Map.<String, String>of()
                    : Map.of("account", account);
            return new Ratebraid.RequestContext() {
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
    @ConditionalOnMissingBean(RatebraidMvcInterceptor.class)
    @ConditionalOnProperty(prefix = "ratebraid.mvc", name = "enabled", havingValue = "true", matchIfMissing = true)
    RatebraidMvcInterceptor ratebraidMvcInterceptor(Ratebraid gate, RatebraidRequestContextResolver resolver) {
        return new RatebraidMvcInterceptor(gate, resolver);
    }

    @Bean
    @ConditionalOnProperty(prefix = "ratebraid.mvc", name = "enabled", havingValue = "true", matchIfMissing = true)
    WebMvcConfigurer ratebraidWebMvcConfigurer(RatebraidMvcInterceptor interceptor, RatebraidProperties properties) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor).order(properties.getMvc().getOrder());
            }
        };
    }
}
