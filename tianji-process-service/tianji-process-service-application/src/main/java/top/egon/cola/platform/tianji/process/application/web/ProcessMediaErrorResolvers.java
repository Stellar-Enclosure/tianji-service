package top.egon.cola.platform.tianji.process.application.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.handler.AbstractHandlerExceptionResolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Closed JSON media error resolvers shared between security infrastructure and web advice. */
public final class ProcessMediaErrorResolvers {
    private ProcessMediaErrorResolvers() { }

    public static HandlerExceptionResolver automationWorkerMediaErrors(RequestMatcher route) {
        return strictCommandMediaErrors(route);
    }

    public static HandlerExceptionResolver strictCommandMediaErrors(RequestMatcher route) {
        return new AbstractHandlerExceptionResolver() {
            @Override
            protected ModelAndView doResolveException(HttpServletRequest request, HttpServletResponse response,
                                                      Object handler, Exception failure) {
                if (response.isCommitted() || !route.matches(request)) return null;
                if (failure instanceof HttpMediaTypeNotSupportedException) {
                    return closedMediaResponse(response, HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE, "TIANJI_UNSUPPORTED_MEDIA_TYPE");
                }
                if (failure instanceof HttpMediaTypeNotAcceptableException) {
                    return closedMediaResponse(response, HttpServletResponse.SC_BAD_REQUEST, "TIANJI_INVALID_COMMAND");
                }
                return null;
            }

            @Override
            public int getOrder() {
                return -1;
            }
        };
    }

    public static HandlerExceptionResolver closedJsonMediaErrors(RequestMatcher route) {
        return closedJsonMediaErrors(route, request -> false);
    }

    public static HandlerExceptionResolver closedJsonMediaErrors(RequestMatcher route, RequestMatcher acceptOnlyRoute) {
        return new AbstractHandlerExceptionResolver() {
            @Override
            protected ModelAndView doResolveException(HttpServletRequest request, HttpServletResponse response,
                                                      Object handler, Exception failure) {
                boolean unsupportedAccept = failure instanceof HttpMediaTypeNotAcceptableException
                        && (route.matches(request) || acceptOnlyRoute.matches(request));
                boolean unsupportedType = failure instanceof HttpMediaTypeNotSupportedException && route.matches(request);
                if ((!unsupportedAccept && !unsupportedType) || response.isCommitted()) return null;
                return closedMediaResponse(response, HttpServletResponse.SC_BAD_REQUEST, "TIANJI_INVALID_COMMAND");
            }

            @Override
            public int getOrder() {
                return -1;
            }
        };
    }

    private static ModelAndView closedMediaResponse(HttpServletResponse response, int status, String code) {
        byte[] body = ("{\"code\":\"" + code + "\",\"correlationId\":null}").getBytes(StandardCharsets.UTF_8);
        response.resetBuffer();
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setContentLength(body.length);
        if (!"HEAD".equalsIgnoreCase( requestMethodSafe() )) {
            try {
                response.getOutputStream().write(body);
            } catch (IOException io) {
                throw new UncheckedIOException(io);
            }
        }
        return new ModelAndView();
    }

    private static String requestMethodSafe() {
        var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes s) {
            return s.getRequest().getMethod();
        }
        return "";
    }
}
