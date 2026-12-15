package com.prism.prismllmgateway.exception;

import org.springframework.http.HttpStatus;

public class PrismApiException extends RuntimeException {
    private final HttpStatus status;
    private final String type;
    private final String code;

    public PrismApiException(HttpStatus status, String type, String message) {
        super(message);
        this.status = status;
        this.type = type;
        this.code = type;
    }

    public HttpStatus getStatus() { return status; }
    public String getType() { return type; }
    public String getCode() { return code; }
}
