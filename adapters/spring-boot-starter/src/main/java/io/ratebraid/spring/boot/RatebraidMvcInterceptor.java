package io.ratebraid.spring.boot;

import io.ratebraid.api.Ratebraid;
import io.ratebraid.api.RetryAfter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.Objects;

/** Checks mapped controller work once per ordinary dispatch, before calling the controller. */
public final class RatebraidMvcInterceptor implements HandlerInterceptor {

    private static final String ADMITTED_ROUTE = RatebraidMvcInterceptor.class.getName() + ".admittedRoute";

    private record Admission(String route, String method, Object handler) {
    }

    private final Ratebraid gate;
    private final RatebraidRequestContextResolver resolver;

    public RatebraidMvcInterceptor(Ratebraid gate, RatebraidRequestContextResolver resolver) {
        this.gate = Objects.requireNonNull(gate, "gate");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        // Do not intercept static resources or unmapped requests. Error handling must not recursively rate-limit.
        if (!(handler instanceof HandlerMethod) || request.getDispatcherType() == DispatcherType.ERROR) {
            return true;
        }
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null) {
            // No trustworthy template: do not silently bypass policy coverage.
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return false;
        }
        String route = pattern.toString();
        var admission = new Admission(route, request.getMethod(), handler);
        if (request.getDispatcherType() == DispatcherType.ASYNC
                && admission.equals(request.getAttribute(ADMITTED_ROUTE))) {
            return true;
        }
        var context = Objects.requireNonNull(resolver.resolve(request, route), "Ratebraid request context");
        long retry = gate.checkNanos(context);
        if (retry > 0L) {
            response.setStatus(429);
            response.setHeader("Cache-Control", "no-store");
            if (retry != Long.MAX_VALUE) {
                response.setHeader("Retry-After", Long.toString(RetryAfter.ofNanos(retry).seconds()));
            }
            return false;
        }
        request.setAttribute(ADMITTED_ROUTE, admission);
        return true;
    }
}
