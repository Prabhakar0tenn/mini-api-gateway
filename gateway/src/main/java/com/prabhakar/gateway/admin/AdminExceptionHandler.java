package com.prabhakar.gateway.admin;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.prabhakar.gateway.admin.AdminDtos.ErrorView;

/** Turns bad admin input into a clean 400 instead of a stack trace. Applies only to AdminController. */
@RestControllerAdvice(assignableTypes = AdminController.class)
public class AdminExceptionHandler {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorView> badValue(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(new ErrorView(HttpStatus.BAD_REQUEST.value(), e.getMessage()));
    }

    /** Malformed JSON, missing body, or an unknown enum value such as {"algorithm":"RANDOM"}. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorView> unreadableBody(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest()
                .body(new ErrorView(HttpStatus.BAD_REQUEST.value(), "Invalid request body"));
    }
}
