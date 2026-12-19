package io.fluxgate.spring.boot;

import io.fluxgate.api.FluxGate;
import jakarta.servlet.http.HttpServletRequest;

/** Convert a matched MVC request to application-trusted admission metadata. */
@FunctionalInterface
public interface FluxGateRequestContextResolver {

    FluxGate.RequestContext resolve(HttpServletRequest request, String canonicalRoute);
}
