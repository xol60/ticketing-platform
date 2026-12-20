package com.ticketing.gateway.filter;

import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpRequest;

import java.util.stream.Collectors;

/**
 * The request path as the router reads it: each segment decoded, without its
 * ";..." parameters.
 *
 * <p>A filter that decides by path must use this and not the raw path. The raw
 * {@code /api/%61dmin/orders} does not start with {@code /api/admin/}, yet the
 * router sends it to the admin page: the role check would be skipped.
 *
 * <p>Log the raw path instead: a decoded one can hold a line break and forge a
 * log line.
 */
final class RoutedPath {

    private RoutedPath() {}

    static String of(ServerHttpRequest request) {
        return request.getPath().elements().stream()
                .map(element -> element instanceof PathContainer.PathSegment segment
                        ? segment.valueToMatch()
                        : element.value())
                .collect(Collectors.joining());
    }
}
