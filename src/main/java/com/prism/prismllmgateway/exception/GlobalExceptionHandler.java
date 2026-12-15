package com.prism.prismllmgateway.exception;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(PrismApiException.class)
    public ResponseEntity<Object> handlePrismException(PrismApiException ex) {
        Map<String, Object> errorBody = Map.of(
                "message", ex.getMessage(),
                "type", ex.getType(),
                "code", ex.getCode()
        );
        return ResponseEntity.status(ex.getStatus()).body(Map.of("error", errorBody));
    }
}