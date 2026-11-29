package com.prabhakar.gateway.proxy;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import jakarta.servlet.http.HttpServletRequest;

/** Turns a ProxyException into a small JSON error body with the right status code. */
@RestControllerAdvice
public class ProxyExceptionHandler {

    @ExceptionHandler(ProxyException.class)
    public ResponseEntity<Map<String, Object>> handle(ProxyException e, HttpServletRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", e.status());
        body.put("error", e.getMessage());
        Object requestId = request.getAttribute(ProxyController.REQUEST_ID_ATTRIBUTE);
        if (requestId != null) {
            body.put("requestId", requestId);
        }
        return ResponseEntity.status(e.status()).body(body);
    }
}
