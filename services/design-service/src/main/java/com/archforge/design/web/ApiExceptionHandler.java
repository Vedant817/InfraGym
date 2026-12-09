package com.archforge.design.web;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Turns the request errors a caller can cause into RFC 7807 answers.
 *
 * <p>Without this, a malformed UUID in a path or unparseable JSON is a 500 with a
 * stack trace in the log -- indistinguishable from a server bug, and retried by
 * clients that treat 5xx as transient. A 400 with the offending field named is both
 * honest and actionable.
 *
 * <p>Deliberately not handling every exception: an unexpected failure is a 500, and
 * pretending otherwise would hide a real defect.
 */
@Slf4j
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail statusException(ResponseStatusException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(exception.getStatusCode(),
                exception.getReason() == null ? exception.getMessage() : exception.getReason());
        problem.setTitle(exception.getStatusCode() instanceof HttpStatus status
                ? status.getReasonPhrase() : "Request failed");
        return problem;
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail unreadable(HttpMessageNotReadableException exception) {
        log.debug("Unreadable request body: {}", exception.getMessage());
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "The request body is not valid JSON for this endpoint.");
        problem.setTitle("Unreadable request body");
        return problem;
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ProblemDetail wrongType(MethodArgumentTypeMismatchException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "'" + exception.getName() + "' has the wrong format.");
        problem.setTitle("Invalid request parameter");
        problem.setProperty("parameter", exception.getName());
        return problem;
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    ProblemDetail missingParameter(MissingServletRequestParameterException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "'" + exception.getParameterName() + "' is required.");
        problem.setTitle("Missing request parameter");
        problem.setProperty("parameter", exception.getParameterName());
        return problem;
    }
}
