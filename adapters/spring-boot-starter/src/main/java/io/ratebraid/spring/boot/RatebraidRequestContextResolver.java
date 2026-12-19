package io.ratebraid.spring.boot;

import io.ratebraid.api.Ratebraid;
import jakarta.servlet.http.HttpServletRequest;

/** Convert a matched MVC request to application-trusted admission metadata. */
@FunctionalInterface
public interface RatebraidRequestContextResolver {

    Ratebraid.RequestContext resolve(HttpServletRequest request, String canonicalRoute);
}
